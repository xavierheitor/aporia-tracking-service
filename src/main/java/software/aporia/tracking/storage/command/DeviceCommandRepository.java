package software.aporia.tracking.storage.command;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import software.aporia.tracking.protocol.suntech.SuntechCommandValidator;

/**
 * Persiste comandos por tenant e dispositivo e controla a idempotência das solicitações genéricas.
 *
 * <p>
 * A entrada pública exige transação aberta, bloqueia a linha do dispositivo e mantém o bloqueio até o commit,
 * serializando idempotência, capacidade da fila e inserção. Cada solicitação carrega solicitante e chave de requisição
 * para auditoria e para o índice único que a torna repetível com segurança.
 * </p>
 */
public final class DeviceCommandRepository {

    /**
     * Sob o bloqueio do dispositivo, reaproveita a requisição idempotente ou cria o comando genérico auditado na
     * transação aberta.
     *
     * <p>
     * A chave de idempotência é o par ({@code requested_by}, {@code request_key}) dentro do tenant e do dispositivo,
     * coerente com o índice {@code uq_commands_request}. A repetição é verificada antes da capacidade, que conta
     * somente comandos {@code queued} e recusa o décimo primeiro. Um dispositivo desabilitado, de outro tenant ou de
     * protocolo diferente de {@code suntech} resulta em vazio. O prazo do comando é de 120 segundos e o chamador deve
     * confirmar a transação.
     * </p>
     *
     * @param connection  conexão JDBC usada pelo chamador
     * @param tenantId    identificador do tenant que delimita a operação
     * @param deviceId    identificador do equipamento cadastrado
     * @param principalId identificador do solicitante auditado
     * @param requestKey  chave que identifica repetições da mesma solicitação
     * @param payload     bytes do comando Suntech, normalizados com CR antes da persistência
     * @return UUID da solicitação criada ou existente, ou vazio para dispositivo inelegível
     * @throws SQLException          se a operação JDBC falhar
     * @throws QueueFullException    se a fila já contiver dez consultas pendentes para o equipamento
     * @throws IllegalStateException se a conexão usar autocommit
     * @throws NullPointerException  se algum identificador obrigatório for nulo
     */
    public Optional<UUID> enqueueCommand(
            Connection connection,
            UUID tenantId,
            UUID deviceId,
            UUID principalId,
            UUID requestKey,
            byte[] payload) throws SQLException {
        Objects.requireNonNull(connection);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(deviceId);
        Objects.requireNonNull(principalId);
        Objects.requireNonNull(requestKey);
        Objects.requireNonNull(payload, "payload");

        if (connection.getAutoCommit())
            throw new IllegalStateException("ENQUEUE_REQUIRES_TRANSACTION");
        // O protocolo e a habilitação delimitam o dispositivo válido; FOR UPDATE serializa as operações desta linha até
        // o commit.
        try (var statement = connection.prepareStatement("""
                SELECT identity FROM devices WHERE tenant_id=? AND id=? AND protocol='suntech'
                AND enabled FOR UPDATE
                """)) {
            statement.setObject(1, tenantId);
            statement.setObject(2, deviceId);
            try (var row = statement.executeQuery()) {
                if (!row.next())
                    return Optional.empty();

                String identity = row.getString("identity");

                byte[] normalizedPayload = payload.clone();

                var validator = new SuntechCommandValidator();

                validator.validate(normalizedPayload, identity);

                if (normalizedPayload[normalizedPayload.length - 1] != '\r') {

                    normalizedPayload = Arrays.copyOf(
                            normalizedPayload,
                            normalizedPayload.length + 1);

                    normalizedPayload[normalizedPayload.length - 1] = '\r';
                }

                validator.validate(normalizedPayload, identity);
                // O bloqueio da linha serializa a verificação de idempotência e do limite da fila até o commit.
                try (var previous = connection.prepareStatement("""
                        SELECT id, payload FROM device_commands WHERE tenant_id=? AND device_id=?
                        AND requested_by=? AND request_key=?
                        """)) {
                    previous.setObject(1, tenantId);
                    previous.setObject(2, deviceId);
                    previous.setObject(3, principalId);
                    previous.setObject(4, requestKey);
                    try (var ids = previous.executeQuery()) {
                        if (ids.next()) {

                            byte[] existingPayload = ids.getBytes("payload");

                            if (!Arrays.equals(existingPayload, normalizedPayload)) {
                                throw new IllegalArgumentException(
                                        "IDEMPOTENCY_PAYLOAD_MISMATCH");
                            }

                            return Optional.of(
                                    ids.getObject("id", UUID.class));
                        }
                    }
                }
                // A capacidade considera apenas comandos ainda na fila; reservas e envios não ocupam vaga.
                try (var capacity = connection.prepareStatement("""
                        SELECT count(*) FROM device_commands WHERE tenant_id=? AND device_id=? AND status='queued'
                        """)) {
                    capacity.setObject(1, tenantId);
                    capacity.setObject(2, deviceId);
                    try (var count = capacity.executeQuery()) {
                        count.next();
                        if (count.getInt(1) >= 10)
                            throw new QueueFullException();
                    }
                }

                return Optional.of(
                        enqueue(
                                connection,
                                tenantId,
                                deviceId,
                                "suntech",
                                normalizedPayload,
                                Instant.now().plusSeconds(120),
                                principalId,
                                requestKey));
            }
        }
    }

    /**
     * Enfileira e autoriza na mesma transação, preservando a chave e a autorização originais na repetição.
     * O chamador verifica a permissão do operador e confirma o commit; recusa desfaz os efeitos desta chamada.
     *
     * @param connection transação do chamador
     * @param tenantId tenant proprietário
     * @param deviceId destinatário
     * @param principalId solicitante
     * @param requestKey chave idempotente
     * @param payload comando genérico
     * @param authorizedBy operador autorizado pelo chamador
     * @return comando criado ou original, ou vazio para dispositivo inelegível
     * @throws SQLException se o banco falhar
     * @throws IllegalStateException se a autorização for recusada ou faltar transação
     */
    public Optional<UUID> enqueueAuthorizedCommand(Connection connection, UUID tenantId, UUID deviceId,
            UUID principalId, UUID requestKey, byte[] payload, UUID authorizedBy) throws SQLException {
        Objects.requireNonNull(authorizedBy);
        if (connection.getAutoCommit()) throw new IllegalStateException("ENQUEUE_REQUIRES_TRANSACTION");
        var savepoint = connection.setSavepoint();
        try {
            var command = enqueueCommand(connection, tenantId, deviceId, principalId, requestKey, payload);
            if (command.isPresent() && !authorize(connection, tenantId, deviceId, command.orElseThrow(), authorizedBy)) {
                throw new IllegalStateException("COMMAND_AUTHORIZATION_REJECTED");
            }
            connection.releaseSavepoint(savepoint);
            return command;
        } catch (SQLException | RuntimeException error) {
            try {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
            } catch (SQLException rollbackError) {
                error.addSuppressed(rollbackError);
            }
            throw error;
        }
    }

    /**
     * Indica que o dispositivo atingiu o limite de consultas enfileiradas.
     *
     * <p>
     * É não verificada para que a recusa de capacidade siga o mesmo caminho de erro das demais rejeições de entrada.
     * </p>
     */
    public static final class QueueFullException extends IllegalStateException {
        /** Versão da forma serializada desta exceção. */
        @java.io.Serial
        private static final long serialVersionUID = 1L;
    }

    /**
     * Persiste o comando no escopo do dispositivo habilitado e preserva os dados de auditoria quando fornecidos.
     *
     * <p>
     * Valida protocolo não vazio, payload entre 1 e 8192 bytes e prazo futuro. O {@code INSERT ... SELECT} repete o
     * escopo de tenant, dispositivo, protocolo e habilitação, além de derivar tenant e protocolo do cadastro; zero
     * linhas inseridas indicam dispositivo desconhecido ou desabilitado. Não confirma a transação.
     * </p>
     *
     * @param connection  conexão JDBC usada pelo chamador
     * @param tenantId    identificador do tenant que delimita a operação
     * @param deviceId    identificador do equipamento cadastrado
     * @param protocol    identificador do protocolo do equipamento
     * @param payload     bytes do conteúdo da mensagem
     * @param expiresAt   instante limite da solicitação
     * @param principalId identificador do solicitante auditado
     * @param requestKey  chave que identifica repetições da mesma solicitação
     * @return UUID do comando inserido
     * @throws SQLException             se a operação JDBC falhar
     * @throws IllegalArgumentException se protocolo, payload ou prazo forem inválidos, ou se o dispositivo não for
     *                                  elegível
     * @throws NullPointerException     se um argumento obrigatório for nulo
     */
    private UUID enqueue(
            Connection connection,
            UUID tenantId,
            UUID deviceId,
            String protocol,
            byte[] payload,
            Instant expiresAt,
            UUID principalId,
            UUID requestKey) throws SQLException {
        Objects.requireNonNull(connection);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(deviceId);
        Objects.requireNonNull(protocol);
        Objects.requireNonNull(payload);
        Objects.requireNonNull(expiresAt);

        if (protocol.isBlank()) {
            throw new IllegalArgumentException("INVALID_PROTOCOL");
        }

        if (payload.length == 0 || payload.length > 8192) {
            throw new IllegalArgumentException("INVALID_COMMAND_PAYLOAD");
        }

        if (!expiresAt.isAfter(Instant.now())) {
            throw new IllegalArgumentException("INVALID_EXPIRATION");
        }

        UUID commandId = UUID.randomUUID();

        // O cadastro é a fonte de tenant e protocolo; o SELECT impede inserir um comando para dispositivo ausente, de
        // outro tenant ou desabilitado.
        String sql = """
                INSERT INTO device_commands (
                    id,
                    tenant_id,
                    device_id,
                    protocol,
                    payload,
                    status,
                    expires_at, requested_by, request_key
                )
                SELECT
                    ?, d.tenant_id, d.id, d.protocol,
                    ?, 'queued', ?, ?, ?
                FROM devices d
                WHERE d.tenant_id = ?
                  AND d.id = ?
                  AND d.protocol = ?
                  AND d.enabled = true
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql)) {

            statement.setObject(1, commandId);
            statement.setBytes(2, payload);
            statement.setObject(
                    3,
                    expiresAt.atOffset(java.time.ZoneOffset.UTC));
            statement.setObject(4, principalId);
            statement.setObject(5, requestKey);
            statement.setObject(6, tenantId);
            statement.setObject(7, deviceId);
            statement.setString(8, protocol);

            int inserted = statement.executeUpdate();

            if (inserted != 1) {
                throw new IllegalArgumentException(
                        "UNKNOWN_OR_DISABLED_DEVICE");
            }
        }

        return commandId;
    }

    /**
     * Cancela um comando pendente ou encerra manualmente a espera por uma resposta.
     *
     * O cancelamento não desfaz operações já transmitidas ao equipamento.
     *
     * @param connection conexão JDBC do chamador
     * @param tenantId   tenant proprietário do comando
     * @param deviceId   equipamento destinatário
     * @param commandId  identificador do comando
     * @param cancelledBy operador responsável pelo encerramento manual
     * @return verdadeiro quando o cancelamento foi realizado
     * @throws SQLException se a operação JDBC falhar
     */
    public boolean cancel(
            Connection connection,
            UUID tenantId,
            UUID deviceId,
            UUID commandId,
            UUID cancelledBy) throws SQLException {

        Objects.requireNonNull(cancelledBy);
        Objects.requireNonNull(connection);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(deviceId);
        Objects.requireNonNull(commandId);

        String sql = """
                UPDATE device_commands
                SET status = 'cancelled',
                    claim_token = NULL,
                    error_code = 'CANCELLED_BY_OPERATOR',
                    cancelled_by = ?, cancelled_at = clock_timestamp()
                WHERE tenant_id = ?
                  AND device_id = ?
                  AND id = ?
                  AND status IN ('queued', 'sent')
                """;

        try (var statement = connection.prepareStatement(sql)) {

            statement.setObject(1, cancelledBy);
            statement.setObject(2, tenantId);
            statement.setObject(3, deviceId);
            statement.setObject(4, commandId);

            return statement.executeUpdate() == 1;
        }
    }

    /**
     * Registra a autorização de execução de um comando que ainda está aguardando envio.
     *
     * O chamador deve verificar previamente as permissões do operador responsável pela autorização.
     * Exige transação aberta; uma autorização já existente é reconhecida sem modificar seu operador,
     * instante ou estado. Novas concessões exigem fila e prazo vigente.
     *
     * @param connection transação do chamador
     * @param tenantId tenant proprietário
     * @param deviceId destinatário
     * @param commandId comando a autorizar
     * @param authorizedBy operador verificado pelo chamador
     * @return verdadeiro para concessão nova ou já existente, falso para comando inelegível
     * @throws SQLException se o banco falhar
     * @throws IllegalStateException se a conexão usar autocommit
     */
    public boolean authorize(
            Connection connection,
            UUID tenantId,
            UUID deviceId,
            UUID commandId,
            UUID authorizedBy) throws SQLException {

        Objects.requireNonNull(connection);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(deviceId);
        Objects.requireNonNull(commandId);
        Objects.requireNonNull(authorizedBy);

        if (connection.getAutoCommit()) {
            throw new IllegalStateException("AUTHORIZATION_REQUIRES_TRANSACTION");
        }
        // O bloqueio impede que uma reserva atravesse a leitura idempotente e a concessão.
        try (var existing = connection.prepareStatement("""
                SELECT authorized_at FROM device_commands
                WHERE tenant_id=? AND device_id=? AND id=? FOR UPDATE
                """)) {
            existing.setObject(1, tenantId);
            existing.setObject(2, deviceId);
            existing.setObject(3, commandId);
            try (var row = existing.executeQuery()) {
                if (!row.next()) return false;
                if (row.getObject(1) != null) return true;
            }
        }

        String sql = """
                UPDATE device_commands
                SET authorized_by = ?,
                    authorized_at = clock_timestamp()
                WHERE tenant_id = ?
                  AND device_id = ?
                  AND id = ?
                  AND status = 'queued'
                  AND authorized_at IS NULL
                  AND expires_at > clock_timestamp()
                """;

        try (var statement = connection.prepareStatement(sql)) {

            statement.setObject(1, authorizedBy);
            statement.setObject(2, tenantId);
            statement.setObject(3, deviceId);
            statement.setObject(4, commandId);

            return statement.executeUpdate() == 1;
        }
    }

}
