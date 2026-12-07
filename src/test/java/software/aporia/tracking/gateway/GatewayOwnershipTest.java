package software.aporia.tracking.gateway;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import software.aporia.tracking.command.dispatcher.DispatchOwner;
import software.aporia.tracking.observability.metrics.CommandMetrics;
import software.aporia.tracking.observability.metrics.GatewayMetrics;

/** Protege a inicialização sem fallback e a identidade persistente do emissor. */
class GatewayOwnershipTest {
    @TempDir Path directory;

    /** Configuração ausente ou arquivo inválido impedem a partida antes de aceitar clientes. */
    @Test
    void rejectsMissingOrInvalidOwnership() throws Exception {
        var meters = new SimpleMeterRegistry();
        try {
            var db = mock(DataSource.class);
            var metrics = new GatewayMetrics(meters);
            var commands = new CommandMetrics(meters);
            assertThrows(IllegalArgumentException.class,
                    () -> new TcpGateway(db, "127.0.0.1", 0, "auto", "", metrics, commands));
            Path file = directory.resolve("owner");
            Files.writeString(file, "invalid");
            var gateway = new TcpGateway(db, "127.0.0.1", 0, "auto", file.toString(), metrics, commands);
            assertThrows(IOException.class, gateway::start);
            assertFalse(gateway.isRunning());
            Files.writeString(file, "");
            assertThrows(IOException.class, gateway::start);
            assertEquals("", Files.readString(file));
        } finally {
            meters.close();
        }
    }

    /** O bloqueio impede outro emissor e o UUID permanece estável após fechar e reabrir. */
    @Test
    void preservesIdentityAndExclusiveOwnership() throws Exception {
        Path file = directory.resolve("owner");
        java.util.UUID id;
        try (var owner = DispatchOwner.open(file)) {
            synchronized (owner) { id = owner.id(); }
            assertThrows(IOException.class, () -> DispatchOwner.open(file));
        }
        try (var owner = DispatchOwner.open(file)) {
            synchronized (owner) { assertEquals(id, owner.id()); }
        }
    }
}
