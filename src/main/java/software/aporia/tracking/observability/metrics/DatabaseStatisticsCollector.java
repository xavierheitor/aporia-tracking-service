package software.aporia.tracking.observability.metrics;

import java.sql.SQLException;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import software.aporia.tracking.storage.monitoring.DatabaseStatisticsRepository;

/**
 * Executa a coleta periódica das estatísticas de armazenamento do PostgreSQL no perfil monitor.
 *
 * <p>
 * Falhas preservam o último snapshot válido e são contabilizadas sem interromper as próximas coletas.
 * </p>
 */
public final class DatabaseStatisticsCollector {

    /** Logger das falhas de coleta. */
    private static final Logger log = LoggerFactory.getLogger(
            DatabaseStatisticsCollector.class);

    /** Repositório responsável pelas consultas de armazenamento. */
    private final DatabaseStatisticsRepository repository;

    /** Publicador dos snapshots e métricas de coleta. */
    private final DatabaseStatisticsMetrics metrics;

    /**
     * Configura as dependências do coletor.
     *
     * @param repository repositório de estatísticas
     * @param metrics    publicador das métricas
     * @throws NullPointerException se uma dependência for nula
     */
    public DatabaseStatisticsCollector(
            DatabaseStatisticsRepository repository,
            DatabaseStatisticsMetrics metrics) {

        this.repository = Objects.requireNonNull(repository);

        this.metrics = Objects.requireNonNull(metrics);
    }

    /**
     * Atualiza as estatísticas de armazenamento e registra o resultado e a duração da coleta.
     */
    @Scheduled(fixedDelayString = "${tracking.monitor.storage-collection-interval-ms}")
    public void collect() {

        long startedAt = System.nanoTime();

        try {

            metrics.publish(repository.collect());

        } catch (SQLException | RuntimeException error) {

            metrics.collectionFailed();

            log.error(
                    "Database statistics collection failed",
                    error);

        } finally {

            metrics.recordCollectionDuration(
                    System.nanoTime() - startedAt);
        }
    }
}
