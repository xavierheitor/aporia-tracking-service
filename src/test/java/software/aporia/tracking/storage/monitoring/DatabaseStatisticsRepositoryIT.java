package software.aporia.tracking.storage.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.Set;

import org.junit.jupiter.api.Test;

import software.aporia.tracking.support.TestDatabase;

/**
 * Valida a coleta de estatísticas de armazenamento utilizando um banco PostgreSQL real.
 */
public class DatabaseStatisticsRepositoryIT {
        private static final Set<String> EXPECTED_TABLES = Set.of(
                        "tenants",
                        "devices",
                        "assets",
                        "assignments",
                        "device_discoveries",
                        "raw_packets",
                        "messages",
                        "positions",
                        "last_positions",
                        "outbox_events",
                        "device_commands",
                        "device_command_responses");

        /**
         * Verifica se o tamanho do banco é obtido corretamente.
         *
         * @throws SQLException se a coleta falhar
         */
        @Test
        void shouldCollectDatabaseSize() throws SQLException {

                try (var dataSource = TestDatabase.createDataSource()) {

                        var repository = new DatabaseStatisticsRepository(
                                        dataSource,
                                        5);

                        var snapshot = repository.collect();

                        assertTrue(snapshot.databaseSizeBytes() > 0);
                }
        }

        /**
         * Verifica se somente as tabelas operacionais são incluídas no snapshot.
         *
         * @throws SQLException se a coleta falhar
         */
        @Test
        void shouldCollectOnlyOperationalTables()
                        throws SQLException {

                try (var dataSource = TestDatabase.createDataSource()) {

                        var repository = new DatabaseStatisticsRepository(
                                        dataSource,
                                        5);

                        var snapshot = repository.collect();

                        assertEquals(
                                        EXPECTED_TABLES,
                                        snapshot.tables().keySet());
                }
        }

        /**
         * Verifica se os tamanhos e as estimativas de registros possuem valores não negativos.
         *
         * @throws SQLException se a coleta falhar
         */
        @Test
        void shouldReturnValidTableStatistics()
                        throws SQLException {

                try (var dataSource = TestDatabase.createDataSource()) {

                        var repository = new DatabaseStatisticsRepository(
                                        dataSource,
                                        5);

                        var snapshot = repository.collect();

                        assertEquals(
                                        EXPECTED_TABLES,
                                        snapshot.tables().keySet());

                        snapshot.tables().forEach((table, statistics) -> {

                                assertTrue(
                                                statistics.dataBytes() >= 0,
                                                table);

                                assertTrue(
                                                statistics.indexBytes() >= 0,
                                                table);

                                assertTrue(
                                                statistics.totalBytes() >= 0,
                                                table);

                                assertTrue(
                                                statistics.estimatedRows() >= 0,
                                                table);

                                assertTrue(
                                                statistics.deadRows() >= 0,
                                                table);
                        });
                }
        }

        /**
         * Garante que o mapa publicado pelo snapshot não possa ser modificado.
         *
         * @throws SQLException se a coleta falhar
         */
        @Test
        void shouldReturnImmutableSnapshot()
                        throws SQLException {

                try (var dataSource = TestDatabase.createDataSource()) {

                        var repository = new DatabaseStatisticsRepository(
                                        dataSource,
                                        5);

                        var snapshot = repository.collect();

                        assertThrows(
                                        UnsupportedOperationException.class,
                                        () -> snapshot.tables().clear());
                }
        }

        /**
         * Garante que uma falha de conexão seja propagada sem produzir um snapshot inválido.
         */
        @Test
        void shouldPropagateConnectionFailure() {

                var dataSource = TestDatabase.createDataSource();

                var repository = new DatabaseStatisticsRepository(
                                dataSource,
                                5);

                dataSource.close();

                assertThrows(
                                SQLException.class,
                                repository::collect);
        }
}
