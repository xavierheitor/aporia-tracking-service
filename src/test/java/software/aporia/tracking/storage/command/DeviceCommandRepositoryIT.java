package software.aporia.tracking.storage.command;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;

import software.aporia.tracking.protocol.suntech.FirmwareVersionRequest;
import software.aporia.tracking.support.CommandTestFixtures;
import software.aporia.tracking.support.TestDatabase;
import software.aporia.tracking.support.TestFixtures;

/**
 * Exercita a entrada auditada de produção, seus limites e o isolamento entre tenants.
 *
 * <p>
 * O schema é isolado por JVM e cada cenário cria um tenant próprio com {@link TestFixtures}. A conexão do teste
 * controla a transação: a entrada de produção exige autocommit desligado, e os registros criados são removidos pelo
 * fechamento da fixture.
 * </p>
 */
class DeviceCommandRepositoryIT {
        /**
         * Repositório de produção exercitado; o teste injeta apenas a conexão transacional.
         */
        private final DeviceCommandRepository repository = new DeviceCommandRepository();

        /**
         * Cenário: equipamento habilitado do tenant da fixture. Ação: enfileira a consulta de firmware auditada e
         * confirma a transação. Resultado: o comando fica em {@code queued}, com protocolo Suntech, payload do
         * cadastro, solicitante e chave gravados, nenhuma tentativa e prazo de aproximadamente 120 segundos.
         *
         * @throws Exception se a preparação ou a verificação falhar
         */
        @Test
        void shouldEnqueueAuditedFirmwareRequest() throws Exception {

                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {
                        byte[] payload = FirmwareVersionRequest.encode(
                                        fixture.deviceIdentity());
                        connection.setAutoCommit(false);
                        UUID principal = UUID.randomUUID();
                        UUID key = UUID.randomUUID();
                        Instant before = Instant.now();
                        UUID id = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        principal,
                                        key,
                                        payload).orElseThrow();
                        connection.commit();
                        // Lê o contrato persistido no escopo do tenant, sem depender do UUID devolvido.
                        try (var query = connection.prepareStatement("""
                                        SELECT protocol,payload,requested_by,request_key,attempts,status,expires_at
                                        FROM device_commands WHERE tenant_id=? AND id=?
                                        """)) {
                                query.setObject(1, fixture.tenantId());
                                query.setObject(2, id);
                                try (var row = query.executeQuery()) {
                                        assertTrue(row.next());
                                        assertEquals("suntech", row.getString("protocol"));
                                        assertArrayEquals(
                                                        FirmwareVersionRequest.encode(fixture.deviceIdentity()),
                                                        row.getBytes("payload"));
                                        assertEquals(principal, row.getObject("requested_by", UUID.class));
                                        assertEquals(key, row.getObject("request_key", UUID.class));
                                        assertEquals(0, row.getInt("attempts"));
                                        assertEquals("queued", row.getString("status"));
                                        // A tolerância cobre a latência entre o relógio do teste e o NOW() do banco.
                                        long delay = Duration.between(
                                                        before,
                                                        row.getObject("expires_at", OffsetDateTime.class).toInstant())
                                                        .toSeconds();
                                        assertTrue(delay >= 119 && delay <= 122);
                                }
                        }
                }
        }

        /**
         * Cenário: equipamento desabilitado na própria transação do teste. Ação: tenta enfileirar a consulta.
         * Resultado: a operação devolve vazio porque o SELECT de elegibilidade não encontra o dispositivo; o rollback
         * descarta o UPDATE e o cenário não deixa estado.
         *
         * @throws Exception se a preparação ou a verificação falhar
         */
        @Test
        void shouldRejectDisabledDevice() throws Exception {
                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {
                        byte[] payload = FirmwareVersionRequest.encode(
                                        fixture.deviceIdentity());
                        connection.setAutoCommit(false);
                        // A desabilitação ainda não foi confirmada: a produção a enxerga e o rollback a descarta.
                        try (
                                        var update = connection
                                                        .prepareStatement(
                                                                        "UPDATE devices SET enabled=false WHERE tenant_id=? AND id=?")
                        ) {
                                update.setObject(1, fixture.tenantId());
                                update.setObject(2, fixture.deviceId());
                                assertEquals(1, update.executeUpdate());
                        }
                        assertTrue(
                                        repository.enqueueCommand(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        UUID.randomUUID(),
                                                        UUID.randomUUID(),
                                                        payload).isEmpty());
                        connection.rollback();
                }
        }

        /**
         * Cenário: um tenant sem cadastro e o tenant proprietário do equipamento. Ação: tenta enfileirar com o tenant
         * aleatório e depois com o proprietário. Resultado: a primeira chamada devolve vazio; a segunda grava o comando
         * em {@code queued}, comprovando o escopo por tenant.
         *
         * @throws Exception se a preparação ou a verificação falhar
         */
        @Test
        void shouldRejectCrossTenantRequest() throws Exception {
                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {
                        byte[] payload = FirmwareVersionRequest.encode(
                                        fixture.deviceIdentity());
                        connection.setAutoCommit(false);
                        // O tenant aleatório não tem vínculo com o dispositivo; a busca falha sem gravar nada.
                        assertTrue(
                                        repository.enqueueCommand(
                                                        connection,
                                                        UUID.randomUUID(),
                                                        fixture.deviceId(),
                                                        UUID.randomUUID(),
                                                        UUID.randomUUID(),
                                                        payload).isEmpty());

                        UUID id = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        UUID.randomUUID(),
                                        UUID.randomUUID(),
                                        payload).orElseThrow();

                        connection.commit();
                        assertEquals(
                                        "queued",
                                        CommandTestFixtures.findStatus(connection, fixture.tenantId(), id)
                                                        .orElseThrow());
                }
        }

        /**
         * Cenário: fila já com dez consultas pendentes para o mesmo equipamento. Ação: repete a requisição original e,
         * em seguida, tenta uma chave nova. Resultado: a repetição devolve o mesmo UUID sem ocupar vaga; a chave nova
         * lança {@link DeviceCommandRepository.QueueFullException}.
         *
         * @throws Exception se a preparação ou a verificação falhar
         */
        @Test
        void shouldPreserveIdempotencyWhenQueueIsFull() throws Exception {
                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {
                        byte[] payload = FirmwareVersionRequest.encode(
                                        fixture.deviceIdentity());
                        connection.setAutoCommit(false);
                        UUID principal = UUID.randomUUID();
                        UUID key = UUID.randomUUID();
                        UUID first = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        principal,
                                        key,
                                        payload).orElseThrow();

                        for (int i = 1; i < 10; i++) {
                                repository.enqueueCommand(
                                                connection,
                                                fixture.tenantId(),
                                                fixture.deviceId(),
                                                principal,
                                                UUID.randomUUID(),
                                                payload).orElseThrow();
                        }

                        connection.commit();

                        assertEquals(
                                        first,
                                        repository.enqueueCommand(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        principal,
                                                        key,
                                                        payload).orElseThrow());

                        assertThrows(
                                        DeviceCommandRepository.QueueFullException.class,
                                        () -> repository.enqueueCommand(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        principal,
                                                        UUID.randomUUID(),
                                                        payload));

                        connection.rollback();
                }
        }

        /**
         * Cenário: conexão em autocommit e, depois, transação aberta. Ação: chama a entrada pública sem transação e com
         * auditoria nula. Resultado: a primeira chamada falha com {@code ENQUEUE_REQUIRES_TRANSACTION}; as seguintes
         * falham com {@link NullPointerException} antes de qualquer gravação. O rollback encerra a transação.
         *
         * @throws Exception se a preparação ou a verificação falhar
         */
        @Test
        void shouldRequireTransactionAndAudit() throws Exception {
                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {
                        byte[] payload = FirmwareVersionRequest.encode(
                                        fixture.deviceIdentity());
                        // A exigência de transação é verificada antes das validações de argumento.
                        var error = assertThrows(
                                        IllegalStateException.class,
                                        () -> repository.enqueueCommand(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        UUID.randomUUID(),
                                                        UUID.randomUUID(),
                                                        payload));

                        assertEquals(
                                        "ENQUEUE_REQUIRES_TRANSACTION",
                                        error.getMessage());

                        connection.setAutoCommit(false);

                        assertThrows(
                                        NullPointerException.class,
                                        () -> repository.enqueueCommand(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        null,
                                                        UUID.randomUUID(),
                                                        payload));

                        assertThrows(
                                        NullPointerException.class,
                                        () -> repository.enqueueCommand(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        UUID.randomUUID(),
                                                        null,
                                                        payload));

                        connection.rollback();
                }
        }

        @Test
        void shouldRejectDifferentPayloadForSameRequestKey()
                        throws Exception {

                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {

                        connection.setAutoCommit(false);

                        UUID principal = UUID.randomUUID();
                        UUID key = UUID.randomUUID();

                        byte[] firstPayload = FirmwareVersionRequest.encode(
                                        fixture.deviceIdentity());

                        byte[] secondPayload = ("CMD;" + fixture.deviceIdentity() + ";03;04;2\r")
                                        .getBytes(StandardCharsets.US_ASCII);

                        repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        principal,
                                        key,
                                        firstPayload).orElseThrow();

                        connection.commit();

                        var error = assertThrows(
                                        IllegalArgumentException.class,
                                        () -> repository.enqueueCommand(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        principal,
                                                        key,
                                                        secondPayload));

                        assertEquals(
                                        "IDEMPOTENCY_PAYLOAD_MISMATCH",
                                        error.getMessage());

                        connection.rollback();
                }
        }

        @Test
        void shouldPreserveIdempotencyAfterPayloadNormalization()
                        throws Exception {

                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {

                        connection.setAutoCommit(false);

                        UUID principal = UUID.randomUUID();
                        UUID key = UUID.randomUUID();

                        byte[] payload = FirmwareVersionRequest.encode(
                                        fixture.deviceIdentity());

                        byte[] payloadWithoutTerminator = Arrays.copyOf(
                                        payload,
                                        payload.length - 1);

                        UUID first = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        principal,
                                        key,
                                        payloadWithoutTerminator).orElseThrow();

                        connection.commit();

                        UUID second = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        principal,
                                        key,
                                        payload).orElseThrow();

                        assertEquals(first, second);

                        connection.rollback();
                }
        }

        @Test
        void shouldAuthorizeQueuedCommand() throws Exception {

                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {

                        connection.setAutoCommit(false);

                        UUID principal = UUID.randomUUID();
                        UUID authorizer = UUID.randomUUID();

                        byte[] payload = ("CMD;" + fixture.deviceIdentity() + ";03;04;2\r")
                                        .getBytes(StandardCharsets.US_ASCII);

                        UUID commandId = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        principal,
                                        UUID.randomUUID(),
                                        payload).orElseThrow();

                        assertTrue(
                                        repository.authorize(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        commandId,
                                                        authorizer));

                        connection.commit();

                        try (var statement = connection.prepareStatement("""
                                        SELECT authorized_by, authorized_at, status
                                        FROM device_commands
                                        WHERE tenant_id = ?
                                          AND device_id = ?
                                          AND id = ?
                                        """)) {

                                statement.setObject(1, fixture.tenantId());
                                statement.setObject(2, fixture.deviceId());
                                statement.setObject(3, commandId);

                                try (var row = statement.executeQuery()) {
                                        assertTrue(row.next());

                                        assertEquals(
                                                        authorizer,
                                                        row.getObject("authorized_by", UUID.class));

                                        assertNotNull(
                                                        row.getObject("authorized_at"));

                                        assertEquals("queued", row.getString("status"));
                                }
                        }

                        connection.rollback();
                }
        }

        @Test
        void shouldRejectCrossTenantAuthorization() throws Exception {

                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {

                        connection.setAutoCommit(false);

                        UUID principal = UUID.randomUUID();

                        UUID commandId = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        principal,
                                        UUID.randomUUID(),
                                        FirmwareVersionRequest.encode(
                                                        fixture.deviceIdentity()))
                                        .orElseThrow();

                        assertFalse(
                                        repository.authorize(
                                                        connection,
                                                        UUID.randomUUID(),
                                                        fixture.deviceId(),
                                                        commandId,
                                                        principal));

                        try (var statement = connection.prepareStatement("""
                                        SELECT authorized_by, authorized_at
                                        FROM device_commands
                                        WHERE tenant_id = ? AND id = ?
                                        """)) {

                                statement.setObject(1, fixture.tenantId());
                                statement.setObject(2, commandId);

                                try (var row = statement.executeQuery()) {
                                        assertTrue(row.next());
                                        assertNull(row.getObject("authorized_by"));
                                        assertNull(row.getObject("authorized_at"));
                                }
                        }

                        connection.rollback();
                }
        }

        @Test
        void shouldCancelQueuedCommandOnlyOnce() throws Exception {

                try (
                                var db = TestDatabase.createDataSource();
                                var fixture = new TestFixtures(db);
                                var connection = db.getConnection()
                ) {

                        connection.setAutoCommit(false);

                        UUID commandId = repository.enqueueCommand(
                                        connection,
                                        fixture.tenantId(),
                                        fixture.deviceId(),
                                        UUID.randomUUID(),
                                        UUID.randomUUID(),
                                        FirmwareVersionRequest.encode(
                                                        fixture.deviceIdentity()))
                                        .orElseThrow();

                        // Outro tenant não pode cancelar o comando.
                        assertFalse(
                                        repository.cancel(
                                                        connection,
                                                        UUID.randomUUID(),
                                                        fixture.deviceId(),
                                                        commandId, UUID.randomUUID()));

                        // O tenant proprietário pode cancelar.
                        assertTrue(
                                        repository.cancel(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        commandId, UUID.randomUUID()));

                        // Um segundo cancelamento não altera o estado.
                        assertFalse(
                                        repository.cancel(
                                                        connection,
                                                        fixture.tenantId(),
                                                        fixture.deviceId(),
                                                        commandId, UUID.randomUUID()));

                        connection.commit();

                        assertEquals(
                                        "cancelled",
                                        CommandTestFixtures.findStatus(
                                                        connection,
                                                        fixture.tenantId(),
                                                        commandId).orElseThrow());

                        connection.rollback();
                }
        }

        /** Verifica atomicidade, repetição após envio e preservação do primeiro autorizador. */
        @Test
        void shouldAtomicallyAuthorizeAndPreserveIdempotentRequest() throws Exception {
                try (var db = TestDatabase.createDataSource(); var fixture = new TestFixtures(db);
                                var c = db.getConnection(); var observer = db.getConnection()) {
                        c.setAutoCommit(false);
                        UUID principal = UUID.randomUUID();
                        UUID key = UUID.randomUUID();
                        UUID operator = UUID.randomUUID();
                        byte[] payload = FirmwareVersionRequest.encode(fixture.deviceIdentity());
                        UUID id = repository.enqueueAuthorizedCommand(c, fixture.tenantId(), fixture.deviceId(),
                                        principal, key, payload, operator).orElseThrow();
                        assertTrue(CommandTestFixtures.findStatus(observer, fixture.tenantId(), id).isEmpty());
                        c.commit();
                        try (var sql = c.prepareStatement("UPDATE device_commands SET status='sent', sent_at=now() WHERE id=?")) {
                                sql.setObject(1, id);
                                assertEquals(1, sql.executeUpdate());
                        }
                        assertEquals(id, repository.enqueueAuthorizedCommand(c, fixture.tenantId(), fixture.deviceId(),
                                        principal, key, payload, UUID.randomUUID()).orElseThrow());
                        try (var sql = c.prepareStatement("SELECT authorized_by FROM device_commands WHERE id=?")) {
                                sql.setObject(1, id);
                                try (var row = sql.executeQuery()) {
                                        assertTrue(row.next());
                                        assertEquals(operator, row.getObject(1, UUID.class));
                                }
                        }
                        assertThrows(IllegalArgumentException.class, () -> repository.enqueueAuthorizedCommand(c,
                                        fixture.tenantId(), fixture.deviceId(), principal, key,
                                        ("CMD;" + fixture.deviceIdentity() + ";03;04;2").getBytes(StandardCharsets.US_ASCII), operator));
                        c.rollback();
                }
        }

        /** Recusa expirados e estados já reservados sem deixar inserções parciais; rollback remove autorização. */
        @Test
        void shouldRejectIneligibleAuthorizationAndRollbackAtomicEnqueue() throws Exception {
                try (var db = TestDatabase.createDataSource(); var fixture = new TestFixtures(db);
                                var c = db.getConnection()) {
                        c.setAutoCommit(false);
                        UUID principal = UUID.randomUUID();
                        UUID key = UUID.randomUUID();
                        byte[] payload = FirmwareVersionRequest.encode(fixture.deviceIdentity());
                        UUID id = repository.enqueueCommand(c, fixture.tenantId(), fixture.deviceId(), principal, key, payload).orElseThrow();
                        try (var sql = c.prepareStatement("UPDATE device_commands SET created_at=now()-interval '5 minutes', expires_at=now()-interval '1 minute' WHERE id=?")) {
                                sql.setObject(1, id);
                                sql.executeUpdate();
                        }
                        assertFalse(repository.authorize(c, fixture.tenantId(), fixture.deviceId(), id, principal));
                        assertThrows(IllegalStateException.class, () -> repository.enqueueAuthorizedCommand(c,
                                        fixture.tenantId(), fixture.deviceId(), principal, key, payload, principal));
                        assertEquals("queued", CommandTestFixtures.findStatus(c, fixture.tenantId(), id).orElseThrow());
                        c.rollback();
                        UUID fresh = repository.enqueueAuthorizedCommand(c, fixture.tenantId(), fixture.deviceId(), principal,
                                        UUID.randomUUID(), payload, principal).orElseThrow();
                        c.rollback();
                        assertTrue(CommandTestFixtures.findStatus(c, fixture.tenantId(), fresh).isEmpty());
                        c.rollback();
                }
        }

        /** Cancelar não interrompe reservas ou escritas; o primeiro operador permanece auditado. */
        @Test
        void shouldAuditCancellationAndRejectInFlightChanges() throws Exception {
                try (var db = TestDatabase.createDataSource(); var fixture = new TestFixtures(db);
                                var c = db.getConnection()) {
                        c.setAutoCommit(false);
                        UUID id = repository.enqueueCommand(c, fixture.tenantId(), fixture.deviceId(), UUID.randomUUID(),
                                        UUID.randomUUID(), FirmwareVersionRequest.encode(fixture.deviceIdentity())).orElseThrow();
                        UUID operator = UUID.randomUUID();
                        for (String state : java.util.List.of("sending", "transmitting")) {
                                var point = c.setSavepoint();
                                try (var sql = c.prepareStatement("UPDATE device_commands SET status=?,claim_token=?,transmission_started_at=now(),claimed_at=now() WHERE id=?")) {
                                        sql.setString(1, state);
                                        sql.setObject(2, UUID.randomUUID());
                                        sql.setObject(3, id);
                                        sql.executeUpdate();
                                }
                                assertFalse(repository.cancel(c, fixture.tenantId(), fixture.deviceId(), id, operator));
                                assertFalse(repository.authorize(c, fixture.tenantId(), fixture.deviceId(), id, operator));
                                c.rollback(point);
                        }
                        assertTrue(repository.cancel(c, fixture.tenantId(), fixture.deviceId(), id, operator));
                        assertFalse(repository.cancel(c, fixture.tenantId(), fixture.deviceId(), id, UUID.randomUUID()));
                        try (var sql = c.prepareStatement("SELECT cancelled_by,cancelled_at,error_code FROM device_commands WHERE id=?")) {
                                sql.setObject(1, id);
                                try (var row = sql.executeQuery()) {
                                        assertTrue(row.next());
                                        assertEquals(operator, row.getObject(1, UUID.class));
                                        assertNotNull(row.getObject(2));
                                        assertEquals("CANCELLED_BY_OPERATOR", row.getString(3));
                                }
                        }
                        c.rollback();
                }
        }

}
