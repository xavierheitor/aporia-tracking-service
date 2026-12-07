package software.aporia.tracking.gateway;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import com.zaxxer.hikari.HikariDataSource;

import software.aporia.tracking.protocol.suntech.FirmwareVersionRequest;
import software.aporia.tracking.storage.command.DeviceCommandRepository;
import software.aporia.tracking.support.CommandTestFixtures;
import software.aporia.tracking.support.TestDatabase;
import software.aporia.tracking.support.TestFixtures;
import software.aporia.tracking.TrackingApplication;

/**
 * Protege o ciclo de comando entre componentes reais: gateway TCP, worker e PostgreSQL.
 *
 * <p>
 * Cada cenário inicia JVMs separadas com os perfis {@code gateway} e {@code worker}, usando logins efêmeros e os grants
 * de {@code docker/postgres/runtime-grants.sql}. Sockets de loopback representam rastreadores e a porta TCP efêmera é
 * lida do log do gateway. A fila, a aprovação de descobertas e a correlação de respostas são observadas pelas tabelas e
 * funções reais, sem atalhos de produção.
 * </p>
 */
class GatewayCommandCycleIT {
    /** Diretório temporário que isola os arquivos gerados pelo cenário. */
    @TempDir
    Path runtime;

    /** Sufixo aleatório que torna exclusivos os nomes de role desta execução. */
    private static final String suffix = UUID.randomUUID().toString().replace("-", "");
    /** Login efêmero do gateway, criado no banco de testes. */
    private static final String gatewayLogin = "gateway_it_" + suffix;
    /** Login efêmero do worker, criado no banco de testes. */
    private static final String workerLogin = "worker_it_" + suffix;
    /** Senha exclusiva do login do gateway nesta execução. */
    private static final String gatewayPassword = UUID.randomUUID().toString();
    /** Senha exclusiva do login do worker nesta execução. */
    private static final String workerPassword = UUID.randomUUID().toString();
    /** Indica que os roles foram criados e podem ser removidos na limpeza. */
    private static boolean rolesCreated;

    /** Perfis de aplicação usados para iniciar gateway ou worker em processos separados. */
    private enum ServiceProfile {
        /** Processo que atende o listener TCP e grava pacotes. */
        GATEWAY("gateway"),
        /** Processo que consome a fila e grava posições. */
        WORKER("worker");

        /** Nome do perfil Spring passado ao processo filho. */
        private final String profile;

        /**
         * Associa o perfil Spring ao nome usado nos argumentos do processo.
         *
         * @param profile nome do perfil Spring
         */
        ServiceProfile(String profile) {
            this.profile = profile;
        }

        /**
         * Devolve o nome do perfil Spring deste serviço.
         *
         * @return nome do perfil usado na linha de comando
         */
        public String profile() {
            return profile;
        }
    }

    /**
     * Cenário: banco de teste isolado sem os logins de runtime. Ação: criar dois roles efêmeros e aplicar o script de
     * grants do deploy no schema da suíte. Resultado: as permissões de gateway e worker ficam disponíveis apenas para
     * processos deste ensaio.
     *
     * @throws Exception se a preparação do banco falhar
     */
    @BeforeAll
    static void provisionRuntimeRoles() throws Exception {
        try (
                var db = TestDatabase.createDataSource();
                var c = db.getConnection();
                var sql = c.createStatement()
        ) {
            c.setAutoCommit(false);
            // Os logins efêmeros substituem os nomes fixos do script, sem alterar os roles de deploy.
            String grants = Files.readString(Path.of("docker/postgres/runtime-grants.sql"))
                    .replace("tracking_gateway", gatewayLogin).replace("tracking_worker", workerLogin);
            // As credenciais aleatórias mantêm os logins exclusivos desta execução.
            sql.execute("CREATE ROLE " + gatewayLogin + " LOGIN PASSWORD '" + gatewayPassword + "'");
            sql.execute("CREATE ROLE " + workerLogin + " LOGIN PASSWORD '" + workerPassword + "'");
            sql.execute(grants);
            c.commit();
            // Só marca sucesso após o commit para a limpeza não remover roles inexistentes.
            rolesCreated = true;
        }
    }

    /**
     * Cenário: roles efêmeros criados por {@link #provisionRuntimeRoles()}. Ação: remover os privilégios e os logins
     * criados para a suíte. Resultado: o banco de teste volta a ficar sem roles desta execução.
     *
     * @throws Exception se a limpeza do banco falhar
     */
    @AfterAll
    static void removeRuntimeRoles() throws Exception {
        if (!rolesCreated)
            return;
        try (
                var db = TestDatabase.createDataSource();
                var c = db.getConnection();
                var sql = c.createStatement()
        ) {
            c.setAutoCommit(false);
            // Só os dois logins gerados nesta execução receberam privilégios no schema de teste.
            sql.execute("DROP OWNED BY " + gatewayLogin + ", " + workerLogin);
            sql.execute("DROP ROLE " + gatewayLogin + ", " + workerLogin);
            c.commit();
        }
    }

    /**
     * Cenário: logins de gateway e worker provisionados com os grants de runtime. Ação: tentar aprovar descoberta,
     * alterar tabela e criar tabela. Resultado: as três operações falham com SQLState {@code 42501} (privilégio
     * insuficiente) em cada login.
     *
     * @throws Exception se a preparação ou a conexão JDBC falhar
     */
    @Test
    void runtimeRolesCannotApproveOrChangeSchema() throws Exception {
        try (var db = TestDatabase.createDataSource()) {
            for (String login : List.of(gatewayLogin, workerLogin)) {
                String password = login.equals(gatewayLogin) ? gatewayPassword : workerPassword;
                try (
                        var c = java.sql.DriverManager.getConnection(db.getJdbcUrl(), login, password);
                        var sql = c.createStatement()
                ) {
                    for (String forbidden : List.of(
                            "SELECT approve_device_discovery(gen_random_uuid(),gen_random_uuid())",
                            "ALTER TABLE devices ADD COLUMN forbidden int",
                            "CREATE TABLE forbidden(id int)")) {
                        // 42501 é insufficient_privilege; sucesso aqui quebraria a separação de papéis.
                        var failure = assertThrows(java.sql.SQLException.class, () -> sql.execute(forbidden));
                        assertEquals("42501", failure.getSQLState());
                    }
                }
            }
        }
    }

    /** Valida permissões efetivas de coluna e operações negadas com o login real do gateway. */
    @Test
    void gatewayCannotAuthorizeOrReadResponsePayload() throws Exception {
        try (var db = TestDatabase.createDataSource();
                var c = java.sql.DriverManager.getConnection(db.getJdbcUrl(), gatewayLogin, gatewayPassword);
                var sql = c.createStatement()) {
            for (String forbidden : List.of(
                    "UPDATE device_commands SET authorized_by=gen_random_uuid()",
                    "UPDATE device_commands SET authorized_at=now()",
                    "UPDATE device_commands SET payload=decode('00','hex')",
                    "UPDATE device_commands SET requested_by=gen_random_uuid()",
                    "UPDATE devices SET enabled=true",
                    "SELECT payload FROM device_command_responses")) {
                assertEquals("42501", assertThrows(java.sql.SQLException.class,
                        () -> sql.execute(forbidden)).getSQLState());
            }
            try (var row = sql.executeQuery("SELECT tenant_id,device_id,response_type,received_at FROM device_command_responses")) {
                assertFalse(row.next());
            }
        }
    }

    /** Grants antigos de tabela ou herdados não podem passar pela verificação de deploy. */
    @Test
    void rejectsUnsafeEffectivePrivileges() throws Exception {
        String grants = Files.readString(Path.of("docker/postgres/runtime-grants.sql"))
                .replace("tracking_gateway", gatewayLogin).replace("tracking_worker", workerLogin);
        try (var db = TestDatabase.createDataSource(); var c = db.getConnection(); var sql = c.createStatement()) {
            c.setAutoCommit(false);
            for (String unsafeGrant : List.of(
                    "GRANT UPDATE ON device_commands TO " + gatewayLogin,
                    "GRANT UPDATE (expires_at) ON device_commands TO " + gatewayLogin,
                    "GRANT UPDATE (identity) ON devices TO " + gatewayLogin,
                    "GRANT SELECT ON device_commands TO " + gatewayLogin + " WITH GRANT OPTION",
                    "GRANT UPDATE (authorized_by) ON device_commands TO " + workerLogin
                            + "; GRANT " + workerLogin + " TO " + gatewayLogin)) {
                try {
                    sql.execute(unsafeGrant);
                    assertEquals("P0001", assertThrows(java.sql.SQLException.class,
                            () -> sql.execute(grants)).getSQLState());
                } finally {
                    c.rollback();
                }
            }
        }
    }

    /**
     * Controla o ciclo de vida de uma JVM iniciada pelo teste.
     *
     * @param process processo filho iniciado para o ensaio
     */
    private record Service(Process process) implements AutoCloseable {
        /**
         * Cenário: JVM filha ainda em execução. Ação: solicitar o encerramento e aguardar até 45 segundos. Resultado:
         * desligamento gracioso ou falha explícita do ensaio.
         */
        @Override
        public void close() {
            // destroy() envia SIGTERM; o prazo cobre o desligamento gracioso do Spring.
            process.destroy();
            try {
                if (!process.waitFor(45, TimeUnit.SECONDS)) {
                    process.destroyForcibly().waitFor();
                    fail("Service did not shut down gracefully");
                }
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while stopping test service", interrupted);
            }
        }
    }

    /**
     * Cenário: schema isolado e perfil de serviço escolhido. Ação: montar a linha de comando e o ambiente da JVM filha
     * e iniciá-la, redirecionando a saída para um arquivo. Resultado: processo em execução com porta TCP efêmera, banco
     * e credenciais do perfil.
     *
     * @param profile perfil de serviço do processo filho
     * @param db      fonte de conexões JDBC para a operação
     * @param log     arquivo que recebe a saída do processo de teste
     * @return processo filho acompanhado pelo cenário
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    private Service start(
            ServiceProfile profile,
            HikariDataSource db,
            Path log) throws Exception {

        var java = Path.of(
                System.getProperty("java.home"),
                "bin",
                "java");

        // O processo filho reutiliza o classpath do surefire para carregar a aplicação.
        var builder = new ProcessBuilder(
                java.toString(),
                "-cp",
                System.getProperty(
                        "surefire.test.class.path",
                        System.getProperty("java.class.path")),
                TrackingApplication.class.getName(),
                "--spring.profiles.active=" + profile.profile(),
                "--management.server.port=0",
                "--management.server.address=127.0.0.1",
                "--server.port=-1",
                "--spring.main.banner-mode=off");

        var env = builder.environment();

        boolean gateway = profile == ServiceProfile.GATEWAY;

        env.put("TRACKING_DB_URL", db.getJdbcUrl());

        env.put(
                "TRACKING_DB_USER",
                gateway ? gatewayLogin : workerLogin);

        env.put(
                "TRACKING_DB_PASSWORD",
                gateway ? gatewayPassword : workerPassword);

        // Porta zero publica uma porta efêmera; o log revela a porta efetivamente aberta.
        env.put("TRACKING_TCP_BIND", "127.0.0.1");
        env.put("TRACKING_TCP_PORT", "0");
        env.put("TRACKING_PROTOCOL", "auto");

        env.put("TRACKING_MONITORING_USER", "monitoring");
        env.put(
                "TRACKING_MONITORING_PASSWORD",
                UUID.randomUUID().toString());

        if (gateway) {
            // Apenas o gateway recebe o arquivo do emissor; o worker não despacha comandos.
            env.put(
                    "TRACKING_DISPATCH_OWNER_FILE",
                    log.resolveSibling(
                            log.getFileName() + ".owner")
                            .toString());
        } else {
            env.remove("TRACKING_DISPATCH_OWNER_FILE");
        }

        return new Service(
                builder.redirectErrorStream(true)
                        .redirectOutput(log.toFile())
                        .start());
    }

    // Os processos são externos à JVM de teste. A espera intercala consultas até o prazo de dez segundos.
    /**
     * Cenário: processo externo ou estado de banco que muda de forma assíncrona. Ação: repetir a condição a cada 25 ms.
     * Resultado: retorno quando ela ocorrer ou falha com a descrição após dez segundos.
     *
     * @param description descrição da observação
     * @param predicate   condição observada até o prazo do cenário
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    private void await(String description, Callable<Boolean> predicate) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < end) {
            if (predicate.call())
                return;
            Thread.sleep(25);
        }
        fail(description);
    }

    /**
     * Cenário: conexão JDBC do cenário e tabela conhecida. Ação: contar os registros filtrados pelo tenant. Resultado:
     * quantidade restrita ao escopo do tenant consultado.
     *
     * @param c      conexão JDBC usada pelo chamador
     * @param table  tabela consultada pelo cenário
     * @param tenant identificador do tenant que delimita a operação
     * @return quantidade de registros no escopo da consulta
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    private int count(Connection c, String table, UUID tenant) throws Exception {
        // O nome da tabela é constante do próprio teste, não entrada externa.
        try (var s = c.prepareStatement("SELECT count(*) FROM " + table + " WHERE tenant_id=?")) {
            s.setObject(1, tenant);
            try (var rows = s.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    /**
     * Cenário: dispositivo cadastrado e com protocolo Suntech. Ação: enfileirar a consulta de firmware em transação com
     * a chave idempotente. Resultado: UUID do comando, o mesmo UUID em repetição da chave, ou nulo para
     * tenant/dispositivo inelegível.
     *
     * @param db        fonte de conexões JDBC para a operação
     * @param fixture   cadastro de teste utilizado no cenário
     * @param tenant    identificador do tenant que delimita a operação
     * @param principal identificador do solicitante auditado
     * @param key       chave que identifica repetições da mesma solicitação
     * @return UUID da consulta, ou nulo se o dispositivo não for elegível
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    private UUID enqueue(
            HikariDataSource db,
            TestFixtures fixture,
            UUID tenant,
            UUID principal,
            UUID key) throws Exception {

        try (var c = db.getConnection()) {
            c.setAutoCommit(false);

            byte[] payload = FirmwareVersionRequest.encode(
                    fixture.deviceIdentity());

            var id = new DeviceCommandRepository().enqueueCommand(
                    c,
                    tenant,
                    fixture.deviceId(),
                    principal,
                    key,
                    payload);

            c.commit();

            return id.orElse(null);
        }
    }

    /**
     * Cenário: gateway iniciado com porta TCP efêmera. Ação: aguardar a linha de escuta no log e extrair a porta.
     * Resultado: porta atribuída pelo sistema operacional.
     *
     * @param gateway processo do gateway iniciado pelo cenário
     * @param log     arquivo com a saída do processo
     * @return porta TCP efetivamente aberta pelo gateway
     * @throws Exception se o processo não publicar a porta no prazo
     */
    private int gatewayPort(Service gateway, Path log) throws Exception {
        var listener = Pattern.compile("Tracking TCP Gateway listening on 127\\.0\\.0\\.1:(\\d+)");
        await("Gateway did not start", () -> {
            // A espera também confirma que o processo continua vivo durante a inicialização.
            assertTrue(gateway.process().isAlive());
            return listener.matcher(Files.readString(log)).find();
        });
        var match = listener.matcher(Files.readString(log));
        assertTrue(match.find());
        return Integer.parseInt(match.group(1));
    }

    /**
     * Cenário: o mesmo dispositivo abre sessão em dois gateways que compartilham o banco. Ação: enfileirar uma consulta
     * de firmware e observar os dois sockets. Resultado: o comando chega apenas ao socket da sessão mais recente; o
     * antigo não recebe bytes.
     *
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    @Test
    void reconnectAcrossGatewaysRoutesCommandToNewSocket() throws Exception {
        Path firstLog = runtime.resolve("first.log");
        Path secondLog = runtime.resolve("second.log");
        try (
                var db = TestDatabase.createDataSource();
                var device = new TestFixtures(db);
                var first = start(ServiceProfile.GATEWAY, db, firstLog);
                var second = start(ServiceProfile.GATEWAY, db, secondLog);
                var c = db.getConnection();
                var oldSocket = new Socket("127.0.0.1", gatewayPort(first, firstLog));
                var newSocket = new Socket("127.0.0.1", gatewayPort(second, secondLog))
        ) {
            // As duas JVMs de gateway compartilham o banco e escutam em portas distintas.
            byte[] alive = ("ALV;" + device.deviceIdentity() + "\r").getBytes(StandardCharsets.US_ASCII);
            oldSocket.getOutputStream().write(alive);
            await("Primeira sessão", () -> count(c, "raw_packets", device.tenantId()) == 1);
            // O ALV registra a segunda sessão e substitui a primeira no banco compartilhado.
            newSocket.getOutputStream().write(alive);
            await("Segunda sessão", () -> count(c, "raw_packets", device.tenantId()) == 2);
            UUID id = enqueue(db, device, device.tenantId(), UUID.randomUUID(), UUID.randomUUID());
            assertNotNull(id);
            newSocket.setSoTimeout(8000);
            byte[] expected = FirmwareVersionRequest.encode(device.deviceIdentity());
            assertArrayEquals(expected, newSocket.getInputStream().readNBytes(expected.length));
            // O prazo curto no socket antigo comprova que o comando não foi duplicado nele.
            oldSocket.setSoTimeout(300);
            assertThrows(java.net.SocketTimeoutException.class, () -> oldSocket.getInputStream().read());
        }
    }

    /**
     * Cenário: comando deixado em "transmitting" por um emissor que não está mais ativo e outro comando na fila. Ação:
     * conectar o dispositivo e enviar uma posição. Resultado: a posição é ingerida, o comando incerto não é reenviado e
     * o segundo permanece "queued".
     *
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    @Test
    void receivesPositionWhilePreviousOwnerIsUnavailable() throws Exception {
        var log = runtime.resolve("replacement.log");
        try (
                var db = TestDatabase.createDataSource();
                var device = new TestFixtures(db);
                var c = db.getConnection();
                var gateway = start(ServiceProfile.GATEWAY, db, log);
                var worker = start(ServiceProfile.WORKER, db, runtime.resolve("worker.log"))
        ) {
            var tenant = device.tenantId();
            UUID interrupted = enqueue(db, device, tenant, UUID.randomUUID(), UUID.randomUUID());
            var dispatch = new software.aporia.tracking.storage.command.DeviceCommandDispatchRepository();
            c.setAutoCommit(false);
            // Reproduz a reserva confirmada e autorizada por um emissor que foi interrompido.
            var claim = dispatch.claimForSession(c, tenant, device.deviceId(), device.sessionToken()).orElseThrow();
            assertEquals(interrupted, claim.id());
            assertTrue(
                    dispatch.authorizeTransmission(
                            c,
                            tenant,
                            interrupted,
                            claim.claimToken(),
                            UUID.randomUUID(),
                            device.deviceIdentity()));
            c.commit();
            c.setAutoCommit(true);
            UUID next = enqueue(db, device, tenant, UUID.randomUUID(), UUID.randomUUID());
            try (var socket = new Socket("127.0.0.1", gatewayPort(gateway, log))) {
                String frame = "STT;" + device.deviceIdentity() + ";013831;20261120;08:45:00;-16.67;-49.25;45.5;1\r";
                socket.getOutputStream().write(frame.getBytes(StandardCharsets.US_ASCII));
                // O worker ingere a posição mesmo com o comando anterior preso em "transmitting".
                await("Posição pela réplica", () -> {
                    assertTrue(worker.process().isAlive());
                    return count(c, "positions", tenant) == 1;
                });
                // Um reenvio indevido produziria bytes antes do vencimento deste prazo de leitura.
                socket.setSoTimeout(1500);
                assertThrows(java.net.SocketTimeoutException.class, () -> socket.getInputStream().read());

                assertEquals("transmitting", CommandTestFixtures.findStatus(c, tenant, interrupted).orElseThrow());
                assertEquals("queued", CommandTestFixtures.findStatus(c, tenant, next).orElseThrow());
            }
        }
    }

    /**
     * Cenário: dispositivo Suntech com fila offline e respostas sem correlação; a mesma porta também recebe a
     * descoberta AVL Teltonika. Ação: enfileirar com idempotência, reconectar, vencer o primeiro comando e enviar
     * respostas. Resultado: isolamento de tenant, primeiro comando "timeout", segundo "sent", posição ingerida e quatro
     * respostas sem command_id.
     *
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    @Test
    void offlineQueueReconnectAndUncorrelatedResponsesThroughProductionEntryPoints() throws Exception {
        Path log = runtime.resolve("gateway.log");
        try (
                var db = TestDatabase.createDataSource();
                var fixture = new TestFixtures(db);
                var gateway = start(ServiceProfile.GATEWAY, db, log);
                var worker = start(ServiceProfile.WORKER, db, runtime.resolve("worker.log"));
                var c = db.getConnection()
        ) {
            int port = gatewayPort(gateway, log);
            try (var teltonika = new TestFixtures(db)) {
                verifyAvl(port, c, teltonika);
            }
            UUID tenant = fixture.tenantId();
            UUID principal = UUID.randomUUID();
            UUID key = UUID.randomUUID();
            // Outro tenant não alcança o dispositivo; a repetição da chave devolve o mesmo comando.
            assertNull(enqueue(db, fixture, UUID.randomUUID(), principal, key));
            UUID first = enqueue(db, fixture, tenant, principal, key);
            assertNotNull(first);
            assertEquals(first, enqueue(db, fixture, tenant, principal, key));
            UUID second = enqueue(db, fixture, tenant, principal, UUID.randomUUID());
            assertNotEquals(first, second);
            assertEquals("queued", CommandTestFixtures.findStatus(c, tenant, first).orElseThrow());

            String identity = fixture.deviceIdentity();
            byte[] alive = ("ALV;" + identity + "\r").getBytes(StandardCharsets.US_ASCII);
            byte[] expected = FirmwareVersionRequest.encode(identity);
            try (var tracker = new Socket("127.0.0.1", port)) {
                tracker.setSoTimeout(8000);
                tracker.getOutputStream().write(alive);
                assertArrayEquals(expected, tracker.getInputStream().readNBytes(expected.length));
                await(
                        "First write was not committed",
                        () -> CommandTestFixtures.findStatus(c, tenant, first).orElseThrow().equals("sent"));
                assertEquals("queued", CommandTestFixtures.findStatus(c, tenant, second).orElseThrow());
            }
            // Antecipa o vencimento para simular a espera pela resposta durante a desconexão.
            try (var s = c.prepareStatement("""
                    UPDATE device_commands SET created_at=now()-interval '3 minutes',
                    expires_at=now()-interval '1 second' WHERE tenant_id=? AND id=? AND status='sent'
                    """)) {
                s.setObject(1, tenant);
                s.setObject(2, first);
                assertEquals(1, s.executeUpdate());
            }
            await(
                    "First command did not time out",
                    () -> CommandTestFixtures.findStatus(c, tenant, first).orElseThrow().equals("timeout"));
            try (var tracker = new Socket("127.0.0.1", port)) {
                tracker.setSoTimeout(8000);
                tracker.getOutputStream().write(alive);
                assertArrayEquals(expected, tracker.getInputStream().readNBytes(expected.length));
                // As respostas não trazem o identificador do comando; não podem ser correlacionadas.
                String res = "RES;" + identity + ";03;04;01;STB.201.1.1.11\r";
                String pos = "RES;STT;" + identity + ";013831;20261120;08:45:00;-16.6700;-49.2500;45.5;1\r";
                tracker.getOutputStream().write(
                        (res + pos + "RPR;" + identity + ";OK;10;13#0\r" + res)
                                .getBytes(StandardCharsets.US_ASCII));
            }
            await("Worker did not process replies", () -> {
                assertTrue(worker.process().isAlive());
                return count(c, "device_command_responses", tenant) == 4;
            });
            assertEquals(1, count(c, "positions", tenant));

            await(
                    "Second command did not complete response wait",
                    () -> CommandTestFixtures.findStatus(
                            c,
                            tenant,
                            second).orElseThrow().equals("response_received"));
            assertEquals("timeout", CommandTestFixtures.findStatus(c, tenant, first).orElseThrow());
            try (var s = c.prepareStatement("""
                    SELECT count(*) FROM device_command_responses
                    WHERE tenant_id=? AND device_id=? AND command_id IS NULL AND result='unknown'
                    """)) {
                s.setObject(1, tenant);
                s.setObject(2, fixture.deviceId());
                try (var responses = s.executeQuery()) {
                    responses.next();
                    assertEquals(4, responses.getInt(1));
                }
            }
        }
    }

    /**
     * Cenário: 200 dispositivos com associação e ativo próprios; o teste só roda com {@code TRACKING_TEST_FLEET=200}.
     * Ação: enviar três rajadas em sockets persistentes, uma por minuto. Resultado: cada rodada é drenada em menos de
     * um minuto, com pacotes, posições e eventos consistentes e uma única tentativa por pacote.
     *
     * @throws Exception se o ambiente isolado ou os processos do ensaio falharem
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "TRACKING_TEST_FLEET", matches = "200")
    void processesTwoHundredDevicesEveryMinute() throws Exception {
        final int fleetSize = 200;
        Path log = runtime.resolve("fleet-gateway.log");
        try (
                var db = TestDatabase.createDataSource();
                var fixture = new TestFixtures(db);
                var c = db.getConnection();
                var gateway = start(ServiceProfile.GATEWAY, db, log);
                var worker = start(ServiceProfile.WORKER, db, runtime.resolve("fleet-worker.log"))
        ) {
            int port = gatewayPort(gateway, log);
            var identities = new ArrayList<String>();
            // Uma associação e um ativo distintos garantem que last_positions represente os 200 veículos.
            try (var insert = c.prepareStatement("""
                    WITH fleet AS MATERIALIZED (
                        SELECT gen_random_uuid() AS device, gen_random_uuid() AS asset,
                               '0000000' || lpad(i::text, 3, '0') AS identity, ?::uuid AS tenant
                        FROM generate_series(1, ?) i
                    ), devices_added AS (
                        INSERT INTO devices(id, tenant_id, protocol, identity)
                        SELECT device, tenant, 'suntech', identity FROM fleet RETURNING id
                    ), assets_added AS (
                        INSERT INTO assets(id, tenant_id, name)
                        SELECT asset, tenant, identity FROM fleet RETURNING id
                    ), assigned AS (
                        INSERT INTO assignments(id, tenant_id, device_id, asset_id, starts_at)
                        SELECT gen_random_uuid(), tenant, device, asset, '2026-01-01 UTC'::timestamptz
                        FROM fleet JOIN devices_added d ON d.id=device JOIN assets_added a ON a.id=asset
                    ) SELECT identity FROM fleet ORDER BY identity
                    """)) {
                insert.setObject(1, fixture.tenantId());
                insert.setInt(2, fleetSize);
                try (var rows = insert.executeQuery()) {
                    while (rows.next())
                        identities.add(rows.getString(1));
                }
            }
            assertEquals(fleetSize, identities.size());
            // Sockets persistentes evitam que a medição inclua o custo de reconexão entre rodadas.
            List<Socket> sockets = new ArrayList<>();
            try {
                for (int i = 0; i < fleetSize; i++)
                    sockets.add(new Socket("127.0.0.1", port));
                long first = System.nanoTime();
                for (int round = 0; round < 3; round++) {
                    // As rodadas começam no minuto 0, 1 e 2 contados a partir do primeiro envio.
                    TimeUnit.NANOSECONDS.sleep(first + TimeUnit.MINUTES.toNanos(round) - System.nanoTime());
                    long start = System.nanoTime();
                    String time = String.format(Locale.ROOT, "08:%02d:00", round);
                    for (int i = 0; i < fleetSize; i++) {
                        String frame = "STT;" + identities.get(i) + ";013831;20261120;" + time
                                + ";-16.6700;-49.2500;45.5;1\r";
                        sockets.get(i).getOutputStream().write(frame.getBytes(StandardCharsets.US_ASCII));
                    }
                    int expected = fleetSize * (round + 1);
                    while (count(c, "positions", fixture.tenantId()) < expected) {
                        assertTrue(gateway.process().isAlive() && worker.process().isAlive());
                        assertTrue(
                                System.nanoTime() - start < TimeUnit.MINUTES.toNanos(1),
                                "Worker did not drain the burst within a minute");
                        TimeUnit.MILLISECONDS.sleep(100);
                    }
                    long elapsed = System.nanoTime() - start;
                    assertTrue(elapsed < TimeUnit.MINUTES.toNanos(1));
                    assertEquals(expected, count(c, "raw_packets", fixture.tenantId()));
                    assertEquals(expected, count(c, "positions", fixture.tenantId()));
                    assertEquals(expected, count(c, "outbox_events", fixture.tenantId()));
                    assertEquals(fleetSize, count(c, "last_positions", fixture.tenantId()));
                    try (var check = c.prepareStatement("""
                            SELECT count(*) FROM raw_packets
                            WHERE tenant_id=? AND (status <> 'processed' OR attempts <> 1)
                            """)) {
                        check.setObject(1, fixture.tenantId());
                        try (var row = check.executeQuery()) {
                            row.next();
                            assertEquals(0, row.getInt(1));
                        }
                    }
                    System.out.printf(
                            Locale.ROOT,
                            "Frota 200: rodada %d, %.2f s, %d posições acumuladas%n",
                            round + 1,
                            elapsed / 1_000_000_000.0,
                            expected);
                }
            } finally {
                for (Socket socket : sockets)
                    socket.close();
            }
        }
    }

    /**
     * Cenário: dispositivo Teltonika desconhecido na mesma porta do gateway. Ação: enviar login e lotes Codec 8/8E
     * inválidos e válidos, aprovar a descoberta, reenviar os lotes e desabilitar o cadastro. Resultado: pendência com
     * metadados, aprovação idempotente, ACKs dos lotes válidos, recusa após a desabilitação e quatro posições
     * persistidas.
     *
     * @param port    porta TCP atribuída ao gateway de teste
     * @param c       conexão JDBC usada pelo chamador
     * @param fixture cadastro de teste utilizado no cenário
     * @throws Exception se a preparação, execução ou verificação do cenário falhar
     */
    private void verifyAvl(int port, Connection c, TestFixtures fixture) throws Exception {
        String imei = "35000" + fixture.deviceIdentity();
        var hex = java.util.HexFormat.of();
        // O login Teltonika usa dois bytes de tamanho (15) seguidos do IMEI em ASCII.
        byte[] login = java.nio.ByteBuffer.allocate(17).putShort((short) 15)
                .put(imei.getBytes(StandardCharsets.US_ASCII)).array();
        // Cada lote traz duas posições nos hemisférios sul e oeste. O lote estendido também inclui um campo de tamanho
        // variável.
        byte[] codec8 = hex.parseHex(
                "00000000000000430802000001a3185c500000e3fc5e80f268ff00007b001f070019000101ef01000000000001a3185c500100e3fc5e80f268ff00007b001f070019000101ef010000000200005a0c");
        byte[] extended = hex.parseHex(
                "00000000000000638e02000001a3185c500000e3fc5e80f268ff00007b001f07001900000002000100ef01000000000000000101000003616263000001a3185c500100e3fc5e80f268ff00007b001f07001900000002000100ef01000000000000000101000003616263020000dd1a");
        UUID approved;
        byte[] invalid = codec8.clone();
        invalid[invalid.length - 1] ^= 1;
        for (byte[] batch : new byte[][] { invalid, codec8, extended }) {
            try (var pending = new Socket("127.0.0.1", port)) {
                pending.setSoTimeout(5000);
                pending.getOutputStream().write(login);
                assertEquals(1, pending.getInputStream().read());
                pending.getOutputStream().write(batch);
                assertEquals(-1, pending.getInputStream().read());
            }
        }
        assertEquals(0, count(c, "raw_packets", fixture.tenantId()));
        try (var query = c.prepareStatement("""
                SELECT id, manufacturer, device_type, wire_format, reported_model, observations
                FROM pending_device_discoveries WHERE protocol='teltonika' AND identity=?
                """)) {
            query.setString(1, imei);
            try (var row = query.executeQuery()) {
                assertTrue(row.next());
                approved = row.getObject(1, UUID.class);
                assertEquals("Teltonika", row.getString(2));
                assertEquals("gps_tracker", row.getString(3));
                assertEquals("Codec 8E", row.getString(4));
                assertNull(row.getString(5));
                assertEquals(2, row.getInt(6));
                assertFalse(row.next());
            }
        }
        try (var approve = c.prepareStatement("SELECT approve_device_discovery(?,?)")) {
            approve.setObject(1, approved);
            approve.setObject(2, fixture.tenantId());
            for (int attempt = 0; attempt < 2; attempt++) {
                try (var row = approve.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals(approved, row.getObject(1, UUID.class));
                }
            }
            approve.setObject(2, UUID.randomUUID());
            var conflict = assertThrows(java.sql.SQLException.class, approve::executeQuery);
            assertTrue(conflict.getMessage().contains("DISCOVERY_ALREADY_APPROVED"));
        }
        try (var update = c.prepareStatement("UPDATE assignments SET device_id=? WHERE tenant_id=? AND device_id=?")) {
            update.setObject(1, approved);
            update.setObject(2, fixture.tenantId());
            update.setObject(3, fixture.deviceId());
            assertEquals(1, update.executeUpdate());
        }
        try (var tracker = new Socket("127.0.0.1", port)) {
            tracker.setSoTimeout(5000);
            tracker.getOutputStream().write(login);
            assertEquals(1, tracker.getInputStream().read());
            tracker.getOutputStream().write(0xff);
            for (byte[] bytes : new byte[][] { codec8, extended, extended }) {
                tracker.getOutputStream().write(bytes);
                assertArrayEquals(new byte[] { 0, 0, 0, 2 }, tracker.getInputStream().readNBytes(4));
            }
            // Desabilitar o cadastro após o login deve impedir a confirmação do lote seguinte.
            try (var disable = c.prepareStatement("UPDATE devices SET enabled=false WHERE tenant_id=? AND id=?")) {
                disable.setObject(1, fixture.tenantId());
                disable.setObject(2, approved);
                assertEquals(1, disable.executeUpdate());
            }
            tracker.getOutputStream().write(codec8);
            assertEquals(-1, tracker.getInputStream().read());
        }
        try (var disabled = new Socket("127.0.0.1", port)) {
            disabled.setSoTimeout(5000);
            disabled.getOutputStream().write(login);
            assertEquals(0, disabled.getInputStream().read());
        }
        await("Worker did not persist both batches", () -> count(c, "positions", fixture.tenantId()) == 4);
        assertEquals(3, count(c, "raw_packets", fixture.tenantId()));
        assertEquals(2, count(c, "messages", fixture.tenantId()));
        try (var s = c.prepareStatement("""
                SELECT count(*),count(DISTINCT reading_index) FROM positions WHERE tenant_id=?
                AND ignition AND ST_X(geom)=-47 AND ST_Y(geom)=-22.8
                """)) {
            s.setObject(1, fixture.tenantId());
            try (var rows = s.executeQuery()) {
                rows.next();
                assertEquals(4, rows.getInt(1));
                assertEquals(2, rows.getInt(2));
            }
        }
    }
}
