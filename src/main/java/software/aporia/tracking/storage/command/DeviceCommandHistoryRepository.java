package software.aporia.tracking.storage.command;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import software.aporia.tracking.command.CommandHistoryEntry;
import software.aporia.tracking.command.DeviceCommandStatus;

/** Consulta mensagens independentes em ordem determinística, sempre por tenant e dispositivo. */
public final class DeviceCommandHistoryRepository {

    /**
     * Retorna as entradas mais recentes sem interpretar criação como transmissão.
     * @param connection conexão do chamador
     * @param tenantId tenant proprietário
     * @param deviceId dispositivo consultado
     * @param limit quantidade entre 1 e 500
     * @return entradas ordenadas por instante, direção e UUID decrescentes
     * @throws SQLException se a leitura falhar
     * @throws IllegalArgumentException se o limite for inválido
     */
    public List<CommandHistoryEntry> findHistory(
            Connection connection,
            UUID tenantId,
            UUID deviceId,
            int limit) throws SQLException {

        Objects.requireNonNull(connection);
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(deviceId);

        if (limit < 1 || limit > 500) {
            throw new IllegalArgumentException(
                    "INVALID_HISTORY_LIMIT");
        }

        String sql = """
                SELECT *
                FROM (
                    SELECT
                        id,
                        tenant_id,
                        device_id,
                        protocol,
                        payload,
                        status,
                        'OUTBOUND' AS direction,
                        created_at AS occurred_at,
                        sent_at AS transmitted_at
                    FROM device_commands
                    WHERE tenant_id = ?
                      AND device_id = ?

                    UNION ALL

                    SELECT
                        id,
                        tenant_id,
                        device_id,
                        protocol,
                        payload,
                        NULL AS status,
                        'INBOUND' AS direction,
                        received_at AS occurred_at,
                        NULL::timestamptz AS transmitted_at
                    FROM device_command_responses
                    WHERE tenant_id = ?
                      AND device_id = ?
                ) AS history
                ORDER BY occurred_at DESC, direction DESC, id DESC
                LIMIT ?
                """;

        var entries = new ArrayList<CommandHistoryEntry>();

        try (var statement = connection.prepareStatement(sql)) {

            statement.setObject(1, tenantId);
            statement.setObject(2, deviceId);
            statement.setObject(3, tenantId);
            statement.setObject(4, deviceId);
            statement.setInt(5, limit);

            try (var row = statement.executeQuery()) {

                while (row.next()) {

                    String status = row.getString("status");
                    OffsetDateTime transmittedAt = row.getObject("transmitted_at", OffsetDateTime.class);

                    entries.add(
                            new CommandHistoryEntry(
                                    row.getObject("id", UUID.class),
                                    row.getObject("tenant_id", UUID.class),
                                    row.getObject("device_id", UUID.class),
                                    row.getString("protocol"),
                                    CommandHistoryEntry.Direction.valueOf(
                                            row.getString("direction")),
                                    new String(
                                            row.getBytes("payload"),
                                            StandardCharsets.US_ASCII),
                                    status == null
                                            ? null
                                            : DeviceCommandStatus.fromDatabase(status),
                                    row.getObject(
                                            "occurred_at",
                                            OffsetDateTime.class).toInstant(),
                                    transmittedAt == null ? null : transmittedAt.toInstant()));
                }
            }
        }

        return List.copyOf(entries);
    }
}