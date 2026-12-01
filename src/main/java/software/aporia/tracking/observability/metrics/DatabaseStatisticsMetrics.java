package software.aporia.tracking.observability.metrics;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToDoubleFunction;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import software.aporia.tracking.storage.monitoring.DatabaseStatisticsSnapshot;
import software.aporia.tracking.storage.monitoring.MonitoredTable;
import software.aporia.tracking.storage.monitoring.TableStatistics;

/**
 * Publica as estatísticas de armazenamento do PostgreSQL a partir do último snapshot coletado.
 *
 * <p>
 * Os gauges não consultam diretamente o banco. A leitura utiliza um snapshot imutável substituído atomicamente após
 * cada coleta bem-sucedida.
 * </p>
 *
 * <p>
 * Enquanto não houver snapshot, os valores retornam {@code NaN}. Falhas de coleta preservam o último snapshot válido e
 * sua idade continua aumentando.
 * </p>
 */
@NullMarked
public final class DatabaseStatisticsMetrics {
        /**
         * Snapshot publicado e instante monotônico da publicação.
         *
         * @param snapshot         estatísticas coletadas
         * @param collectedAtNanos instante da publicação
         */
        private record CollectedSnapshot(
                        DatabaseStatisticsSnapshot snapshot,
                        long collectedAtNanos) {
        }

        /** Último snapshot publicado com sucesso. */
        private final AtomicReference<@Nullable CollectedSnapshot> latest = new AtomicReference<>();

        /** Total de coletas concluídas. */
        private final Counter collectionCompleted;

        /** Total de falhas de coleta. */
        private final Counter collectionErrors;

        /** Duração dos ciclos de coleta. */
        private final Timer collectionDuration;

        /**
         * Registra as métricas de armazenamento.
         *
         * @param registry registro Micrometer do contexto
         */
        public DatabaseStatisticsMetrics(MeterRegistry registry) {

                collectionCompleted = Counter.builder(
                                "tracking.database.collection.completed")
                                .register(registry);

                collectionErrors = Counter.builder(
                                "tracking.database.collection.errors")
                                .register(registry);

                collectionDuration = Timer.builder(
                                "tracking.database.collection.duration")
                                .publishPercentileHistogram()
                                .register(registry);

                Gauge.<@NonNull DatabaseStatisticsMetrics>builder(
                                "tracking.database.size",
                                this,
                                DatabaseStatisticsMetrics::databaseSizeBytes)
                                .baseUnit("bytes")
                                .register(registry);

                Gauge.<@NonNull DatabaseStatisticsMetrics>builder(
                                "tracking.database.snapshot.age",
                                this,
                                DatabaseStatisticsMetrics::snapshotAgeSeconds)
                                .baseUnit("seconds")
                                .register(registry);

                Gauge.<@NonNull DatabaseStatisticsMetrics>builder(
                                "tracking.database.snapshot.available",
                                this,
                                metrics -> metrics.latest.get() == null
                                                ? 0.0
                                                : 1.0)
                                .register(registry);

                // Registra somente tabelas conhecidas, evitando crescimento descontrolado das séries Prometheus.
                for (MonitoredTable monitoredTable : MonitoredTable.values()) {

                        String table = monitoredTable.tableName();

                        registerTableGauge(
                                        registry,
                                        "tracking.database.table.data.size",
                                        table,
                                        TableStatistics::dataBytes,
                                        "bytes");

                        registerTableGauge(
                                        registry,
                                        "tracking.database.table.index.size",
                                        table,
                                        TableStatistics::indexBytes,
                                        "bytes");

                        registerTableGauge(
                                        registry,
                                        "tracking.database.table.total.size",
                                        table,
                                        TableStatistics::totalBytes,
                                        "bytes");

                        registerTableGauge(
                                        registry,
                                        "tracking.database.table.rows.estimated",
                                        table,
                                        TableStatistics::estimatedRows,
                                        null);

                        registerTableGauge(
                                        registry,
                                        "tracking.database.table.rows.dead",
                                        table,
                                        TableStatistics::deadRows,
                                        null);
                }
        }

        /**
         * Registra um gauge associado a uma tabela.
         *
         * @param registry registro Micrometer
         * @param name     nome da métrica
         * @param table    nome da tabela monitorada
         * @param reader   função que extrai a estatística
         * @param baseUnit unidade base, quando aplicável
         */
        private void registerTableGauge(
                        MeterRegistry registry,
                        String name,
                        String table,
                        ToDoubleFunction<@NonNull TableStatistics> reader,
                        @Nullable String baseUnit) {

                var builder = Gauge
                                .<@NonNull DatabaseStatisticsMetrics>builder(
                                                name,
                                                this,
                                                metrics -> metrics.readTable(
                                                                table,
                                                                reader))
                                .tag("table", table);

                if (baseUnit != null) {
                        builder.baseUnit(baseUnit);
                }

                builder.register(registry);
        }

        /**
         * Extrai uma estatística da tabela no snapshot atual.
         *
         * @param table  nome da tabela
         * @param reader função que extrai o valor
         * @return valor coletado ou NaN quando indisponível
         */
        private double readTable(
                        String table,
                        ToDoubleFunction<@NonNull TableStatistics> reader) {

                CollectedSnapshot current = latest.get();

                if (current == null) {
                        return Double.NaN;
                }

                TableStatistics statistics = current.snapshot().tables().get(table);

                if (statistics == null) {
                        return Double.NaN;
                }

                return reader.applyAsDouble(statistics);
        }

        /**
         * Retorna o tamanho total do banco.
         *
         * @return tamanho em bytes ou NaN sem snapshot
         */
        public double databaseSizeBytes() {

                CollectedSnapshot current = latest.get();

                if (current == null) {
                        return Double.NaN;
                }

                return current.snapshot().databaseSizeBytes();
        }

        /**
         * Calcula a idade do último snapshot publicado.
         *
         * @return idade em segundos ou NaN sem snapshot
         */
        public double snapshotAgeSeconds() {

                CollectedSnapshot current = latest.get();

                if (current == null) {
                        return Double.NaN;
                }

                return (System.nanoTime()
                                - current.collectedAtNanos())
                                / 1_000_000_000.0;
        }

        /**
         * Publica atomicamente um novo snapshot.
         *
         * @param snapshot estatísticas coletadas pelo repositório
         * @throws NullPointerException se o snapshot for nulo
         */
        public void publish(DatabaseStatisticsSnapshot snapshot) {

                latest.set(
                                new CollectedSnapshot(
                                                Objects.requireNonNull(snapshot),
                                                System.nanoTime()));

                collectionCompleted.increment();
        }

        /**
         * Contabiliza uma falha sem descartar o snapshot anterior.
         */
        public void collectionFailed() {

                collectionErrors.increment();
        }

        /**
         * Registra a duração de um ciclo de coleta.
         *
         * @param elapsedNanos duração em nanossegundos
         */
        public void recordCollectionDuration(long elapsedNanos) {

                collectionDuration.record(
                                elapsedNanos,
                                TimeUnit.NANOSECONDS);
        }
}
