package software.aporia.tracking.observability.metrics;

import java.util.Map;

import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import software.aporia.tracking.storage.monitoring.DatabaseStatisticsSnapshot;
import software.aporia.tracking.storage.monitoring.TableStatistics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Valida o contrato das métricas de armazenamento do PostgreSQL.
 *
 * <p>
 * Verifica a publicação dos snapshots, a disponibilidade dos dados, a preservação da última coleta válida e a
 * cardinalidade das métricas por tabela.
 * </p>
 */
@NullMarked
class DatabaseStatisticsMetricsTest {

    /** Registro de métricas isolado por teste. */
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    /** Publicador de estatísticas utilizado nos testes. */
    private final DatabaseStatisticsMetrics metrics = new DatabaseStatisticsMetrics(registry);

    /**
     * Fecha o registro após cada cenário.
     */
    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    /**
     * Verifica se as métricas permanecem indisponíveis antes da primeira coleta.
     */
    @Test
    void shouldReportUnavailableBeforeFirstCollection() {

        assertTrue(Double.isNaN(metrics.databaseSizeBytes()));

        assertTrue(Double.isNaN(metrics.snapshotAgeSeconds()));

        assertEquals(
                0.0,
                registry.get("tracking.database.snapshot.available")
                        .gauge()
                        .value());

        assertTrue(
                Double.isNaN(
                        registry.get("tracking.database.table.total.size")
                                .tag("table", "positions")
                                .gauge()
                                .value()));
    }

    /**
     * Verifica a publicação do tamanho total do banco e a contabilização da coleta concluída.
     */
    @Test
    void shouldPublishDatabaseSize() {

        metrics.publish(
                new DatabaseStatisticsSnapshot(
                        17_021_975L,
                        Map.of()));

        assertEquals(
                17_021_975.0,
                registry.get("tracking.database.size")
                        .gauge()
                        .value());

        assertEquals(
                1.0,
                registry.get("tracking.database.snapshot.available")
                        .gauge()
                        .value());

        assertEquals(
                1.0,
                registry.get("tracking.database.collection.completed")
                        .counter()
                        .count());
    }

    /**
     * Verifica o mapeamento dos indicadores de armazenamento e quantidade de registros da tabela.
     */
    @Test
    void shouldPublishTableStatistics() {

        var table = new TableStatistics(
                8192L,
                49152L,
                57344L,
                15000L,
                10L);

        metrics.publish(
                new DatabaseStatisticsSnapshot(
                        17_021_975L,
                        Map.of("positions", table)));

        assertEquals(
                8192.0,
                registry.get("tracking.database.table.data.size")
                        .tag("table", "positions")
                        .gauge()
                        .value());

        assertEquals(
                49152.0,
                registry.get("tracking.database.table.index.size")
                        .tag("table", "positions")
                        .gauge()
                        .value());

        assertEquals(
                57344.0,
                registry.get("tracking.database.table.total.size")
                        .tag("table", "positions")
                        .gauge()
                        .value());

        assertEquals(
                15000.0,
                registry.get("tracking.database.table.rows.estimated")
                        .tag("table", "positions")
                        .gauge()
                        .value());

        assertEquals(
                10.0,
                registry.get("tracking.database.table.rows.dead")
                        .tag("table", "positions")
                        .gauge()
                        .value());
    }

    /**
     * Verifica se uma nova coleta substitui integralmente o snapshot anterior, inclusive quando o tamanho diminui.
     */
    @Test
    void shouldReplacePreviousSnapshot() {

        metrics.publish(
                new DatabaseStatisticsSnapshot(
                        20000L,
                        Map.of()));

        metrics.publish(
                new DatabaseStatisticsSnapshot(
                        10000L,
                        Map.of()));

        assertEquals(
                10000.0,
                metrics.databaseSizeBytes());

        assertEquals(
                2.0,
                registry.get("tracking.database.collection.completed")
                        .counter()
                        .count());
    }

    /**
     * Garante que uma falha de coleta preserve o último snapshot válido.
     */
    @Test
    void shouldPreserveSnapshotAfterCollectionFailure() {

        metrics.publish(
                new DatabaseStatisticsSnapshot(
                        20000L,
                        Map.of()));

        metrics.collectionFailed();

        assertEquals(
                20000.0,
                metrics.databaseSizeBytes());

        assertEquals(
                1.0,
                registry.get("tracking.database.collection.errors")
                        .counter()
                        .count());

        assertEquals(
                1.0,
                registry.get("tracking.database.snapshot.available")
                        .gauge()
                        .value());
    }

    /**
     * Diferencia uma tabela ausente de uma tabela vazia.
     */
    @Test
    void shouldReportMissingTableAsUnavailable() {

        metrics.publish(
                new DatabaseStatisticsSnapshot(
                        20000L,
                        Map.of()));

        assertTrue(
                Double.isNaN(
                        registry.get("tracking.database.table.rows.estimated")
                                .tag("table", "positions")
                                .gauge()
                                .value()));
    }

    /**
     * Garante que tabelas desconhecidas não criem novas séries de métricas.
     */
    @Test
    void shouldLimitTableCardinality() {

        metrics.publish(
                new DatabaseStatisticsSnapshot(
                        20000L,
                        Map.of(
                                "unknown_table",
                                new TableStatistics(0, 0, 0, 0, 0))));

        assertNull(
                registry.find("tracking.database.table.total.size")
                        .tag("table", "unknown_table")
                        .gauge());

        assertEquals(
                12,
                registry.find("tracking.database.table.total.size")
                        .gauges()
                        .size());
    }

    /**
     * Verifica a contabilização da duração das coletas.
     */
    @Test
    void shouldRecordCollectionDuration() {

        metrics.recordCollectionDuration(1_000_000L);

        assertEquals(
                1L,
                registry.get("tracking.database.collection.duration")
                        .timer()
                        .count());
    }
}
