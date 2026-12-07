-- Aplicar como proprietário do schema depois do Flyway.
--
-- Cria o mínimo de privilégios para gateway e worker. O bloco inicial falha se
-- qualquer login já tiver privilégios administrativos, para não mascarar uma
-- configuração insegura. O script pode ser reaplicado.
DO $$
DECLARE
    runtime_role name;
BEGIN
    FOREACH runtime_role IN ARRAY ARRAY['tracking_gateway', 'tracking_worker'] LOOP
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = runtime_role
                   AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls))
           OR EXISTS (SELECT 1 FROM pg_roles parent
                      WHERE (parent.rolsuper OR parent.rolcreaterole OR parent.rolcreatedb
                             OR parent.rolreplication OR parent.rolbypassrls)
                        AND pg_has_role(runtime_role, parent.oid, 'MEMBER'))
           OR has_database_privilege(runtime_role, current_database(), 'CREATE')
           OR has_schema_privilege(runtime_role, current_schema(), 'CREATE')
           OR has_table_privilege(runtime_role, 'devices', 'INSERT')
           OR has_function_privilege(runtime_role, 'approve_device_discovery(uuid,uuid)', 'EXECUTE') THEN
            RAISE EXCEPTION 'Login de serviço com privilégios administrativos: %', runtime_role;
        END IF;
        -- Sem USAGE no schema, os GRANTs de tabela abaixo não teriam efeito.
        EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I', current_schema(), runtime_role);
    END LOOP;
END
$$;

-- Gateway: lê o cadastro, publica o token da sessão e ingere pacotes crus.
GRANT SELECT ON devices TO tracking_gateway, tracking_worker;
GRANT UPDATE (command_session_token) ON devices TO tracking_gateway;
GRANT INSERT (id, tenant_id, device_id, payload, payload_hash, decoder_version, status, correlation_id)
    ON raw_packets TO tracking_gateway;
GRANT SELECT, INSERT (protocol, identity, manufacturer, device_type, wire_format, reported_model),
    UPDATE (last_seen_at, observations, wire_format, reported_model)
    ON device_discoveries TO tracking_gateway;
-- Gateway/dispatcher: altera apenas as colunas do ciclo de envio do comando.
GRANT SELECT, UPDATE (status, attempts, claimed_at, claim_token, error_code, dispatch_owner,
    transmission_started_at, delivery_unknown_at, sent_at) ON device_commands TO tracking_gateway;
-- Dispatcher: verifica a existência de respostas
-- durante a janela de espera do comando.
GRANT SELECT (
    tenant_id,
    device_id,
    protocol,
    response_type,
    received_at
) ON device_command_responses TO tracking_gateway;

-- Worker: consome a fila, consulta associações e grava o resultado.
GRANT SELECT, UPDATE (status, attempts, available_at, processed_at, error_code)
    ON raw_packets TO tracking_worker;
GRANT SELECT ON assignments TO tracking_worker;
GRANT SELECT, INSERT ON messages, device_command_responses TO tracking_worker;
-- last_positions é upsert: o worker pode inserir e atualizar a linha do ativo.
GRANT INSERT ON positions, outbox_events TO tracking_worker;
GRANT SELECT, INSERT, UPDATE (position_id, recorded_at, received_at) ON last_positions TO tracking_worker;

-- O timeout aguarda o processamento dos pacotes recebidos dentro da janela, sem ler seus bytes.
GRANT SELECT (tenant_id, device_id, status, received_at) ON raw_packets TO tracking_gateway;

-- Verifica privilégios efetivos, incluindo herança, PUBLIC e grants antigos de tabela/coluna.
-- Falha exige correção explícita pelo administrador; não revogamos permissões herdadas silenciosamente.
DO $$
DECLARE
    column_name text;
BEGIN
    FOR column_name IN
        SELECT attname FROM pg_attribute
        WHERE attrelid='device_commands'::regclass AND attnum > 0 AND NOT attisdropped
          AND attname <> ALL (ARRAY['status', 'attempts', 'claimed_at', 'claim_token', 'error_code',
              'dispatch_owner', 'transmission_started_at', 'delivery_unknown_at', 'sent_at'])
    LOOP
        IF has_column_privilege('tracking_gateway', 'device_commands', column_name, 'UPDATE') THEN
            RAISE EXCEPTION 'Gateway pode alterar coluna protegida: %', column_name;
        END IF;
    END LOOP;
    FOR column_name IN
        SELECT attname FROM pg_attribute
        WHERE attrelid='devices'::regclass AND attnum > 0 AND NOT attisdropped
          AND attname <> 'command_session_token'
    LOOP
        IF has_column_privilege('tracking_gateway', 'devices', column_name, 'UPDATE') THEN
            RAISE EXCEPTION 'Gateway pode alterar cadastro protegido: %', column_name;
        END IF;
    END LOOP;
    IF EXISTS (
        SELECT 1 FROM pg_attribute a
        WHERE a.attrelid IN ('devices'::regclass, 'device_commands'::regclass,
                            'device_command_responses'::regclass, 'raw_packets'::regclass)
          AND a.attnum > 0 AND NOT a.attisdropped
          AND has_column_privilege('tracking_gateway', a.attrelid, a.attnum,
              'SELECT WITH GRANT OPTION,INSERT WITH GRANT OPTION,UPDATE WITH GRANT OPTION,REFERENCES WITH GRANT OPTION')
    ) THEN
        RAISE EXCEPTION 'Gateway pode conceder privilégios de runtime';
    END IF;
    IF has_table_privilege('tracking_gateway', 'device_commands', 'INSERT,DELETE,TRUNCATE,TRIGGER,REFERENCES')
       OR has_column_privilege('tracking_gateway', 'device_command_responses', 'payload', 'SELECT')
       OR has_column_privilege('tracking_gateway', 'devices', 'enabled', 'UPDATE')
       OR has_column_privilege('tracking_gateway', 'devices', 'tenant_id', 'UPDATE') THEN
        RAISE EXCEPTION 'Gateway possui privilégios incompatíveis com o dispatcher';
    END IF;
END
$$;
