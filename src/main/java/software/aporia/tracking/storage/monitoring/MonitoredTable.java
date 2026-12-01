package software.aporia.tracking.storage.monitoring;

import org.jspecify.annotations.NullMarked;

/**
 * Define as tabelas operacionais contempladas pelas estatísticas de armazenamento.
 *
 * <p>
 * A lista limita a cardinalidade das métricas e mantém o contrato compartilhado entre coleta e publicação.
 * </p>
 */
@NullMarked
public enum MonitoredTable {

    TENANTS("tenants"),
    DEVICES("devices"),
    ASSETS("assets"),
    ASSIGNMENTS("assignments"),
    DEVICE_DISCOVERIES("device_discoveries"),
    RAW_PACKETS("raw_packets"),
    MESSAGES("messages"),
    POSITIONS("positions"),
    LAST_POSITIONS("last_positions"),
    OUTBOX_EVENTS("outbox_events"),
    DEVICE_COMMANDS("device_commands"),
    DEVICE_COMMAND_RESPONSES("device_command_responses");

    /** Nome da tabela no PostgreSQL. */
    private final String tableName;

    /**
     * Define o nome físico da tabela.
     *
     * @param tableName nome no PostgreSQL
     */
    MonitoredTable(String tableName) {
        this.tableName = tableName;
    }

    /**
     * Retorna o nome físico da tabela.
     *
     * @return nome utilizado nas consultas e métricas
     */
    public String tableName() {
        return tableName;
    }
}
