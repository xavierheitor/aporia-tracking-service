package software.aporia.tracking.storage.monitoring;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import javax.sql.DataSource;

import org.jspecify.annotations.NonNull;

/**
 * Consulta estatísticas de armazenamento do PostgreSQL.
 *
 * <p>
 * As estatísticas são globais, sem recorte de tenant. A coleta utiliza funções de tamanho e estatísticas internas do
 * PostgreSQL, sem executar contagens completas das tabelas.
 * </p>
 *
 * <p>
 * O repositório utiliza conexões somente leitura e aplica um timeout individual a cada consulta.
 * </p>
 */
public final class DatabaseStatisticsRepository {

    /** Consulta o tamanho total do banco de dados atual. */
    private static final String DATABASE_SIZE_SQL = """
            SELECT
                pg_database_size(current_database()) AS size_bytes
            """;

    /** Consulta as estatísticas das tabelas operacionais. */
    private static final String TABLE_STATISTICS_SQL = """
            SELECT
                relname AS table_name,
                pg_table_size(relid) AS data_bytes,
                pg_indexes_size(relid) AS index_bytes,
                pg_total_relation_size(relid) AS total_bytes,
                n_live_tup AS estimated_rows,
                n_dead_tup AS dead_rows
            FROM pg_stat_user_tables
            WHERE schemaname = current_schema()
            AND relname = ANY (?)
            """;

    /** Pool de conexões utilizado durante a coleta. */
    private final DataSource dataSource;

    /** Timeout individual das consultas, em segundos. */
    private final int queryTimeoutSeconds;

    /**
     * Configura a fonte de conexões e o timeout das consultas.
     *
     * @param dataSource          fonte de conexões JDBC
     * @param queryTimeoutSeconds timeout positivo por consulta
     * @throws IllegalArgumentException se o timeout não for positivo
     * @throws NullPointerException     se a fonte de conexões for nula
     */
    public DatabaseStatisticsRepository(
            DataSource dataSource,
            int queryTimeoutSeconds) {

        if (queryTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "Query timeout must be positive");
        }

        this.dataSource = Objects.requireNonNull(dataSource);

        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    /**
     * Coleta o tamanho do banco e as estatísticas das tabelas.
     *
     * <p>
     * O snapshot somente é retornado quando todas as consultas são concluídas. Os valores representam uma amostragem
     * operacional, não uma fotografia física atômica do banco.
     * </p>
     *
     * @return snapshot das estatísticas de armazenamento
     * @throws SQLException se alguma consulta falhar
     */
    public @NonNull DatabaseStatisticsSnapshot collect()
            throws SQLException {

        try (Connection connection = dataSource.getConnection()) {
            connection.setReadOnly(true);
            long databaseSizeBytes = readDatabaseSize(connection);
            Map<String, TableStatistics> tables = readTableStatistics(connection);

            return new DatabaseStatisticsSnapshot(
                    databaseSizeBytes,
                    tables);
        }
    }

    /**
     * Consulta o tamanho total do banco conectado.
     *
     * @param connection conexão JDBC utilizada na coleta
     * @return tamanho do banco em bytes
     * @throws SQLException se a consulta falhar ou não retornar valor
     */
    private long readDatabaseSize(
            Connection connection) throws SQLException {

        try (var statement = connection.prepareStatement(DATABASE_SIZE_SQL)) {
            statement.setQueryTimeout(queryTimeoutSeconds);
            try (var result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException(
                            "Database size result missing");
                }

                return result.getLong("size_bytes");
            }
        }
    }

    /**
     * Consulta as estatísticas das tabelas operacionais.
     *
     * @param connection conexão JDBC utilizada na coleta
     * @return estatísticas indexadas pelo nome da tabela
     * @throws SQLException se a consulta falhar
     */
    private @NonNull Map<String, TableStatistics> readTableStatistics(
            Connection connection) throws SQLException {

        Map<String, TableStatistics> tables = new HashMap<>();

        String[] tableNames = Arrays.stream(MonitoredTable.values())
                .map(MonitoredTable::tableName)
                .toArray(String[]::new);

        var tableArray = connection.createArrayOf(
                "text",
                tableNames);

        try {
            try (var statement = connection.prepareStatement(TABLE_STATISTICS_SQL)) {

                statement.setQueryTimeout(queryTimeoutSeconds);

                statement.setArray(1, tableArray);

                try (var result = statement.executeQuery()) {

                    while (result.next()) {

                        var statistics = new TableStatistics(
                                result.getLong("data_bytes"),
                                result.getLong("index_bytes"),
                                result.getLong("total_bytes"),
                                result.getLong("estimated_rows"),
                                result.getLong("dead_rows"));

                        tables.put(
                                result.getString("table_name"),
                                statistics);
                    }
                }
            }
        } finally {
            tableArray.free();
        }

        return tables;
    }

}
