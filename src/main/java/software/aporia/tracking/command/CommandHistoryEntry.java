package software.aporia.tracking.command;

import java.time.Instant;
import java.util.UUID;

import org.jspecify.annotations.Nullable;

/**
 * Representa uma entrada no histórico bidirecional de comunicação com um equipamento.
 *
 * <p>
 * O status de despacho está presente nas mensagens de saída. Mensagens recebidas possuem status nulo, pois não
 * representam tentativas de transmissão. occurredAt é a criação da saída ou recepção da entrada;
 * transmittedAt é a conclusão da escrita local e permanece nulo antes dela.
 * </p>
 */
public record CommandHistoryEntry(
        UUID id,
        UUID tenantId,
        UUID deviceId,
        String protocol,
        Direction direction,
        String message,
        @Nullable DeviceCommandStatus status,
        Instant occurredAt,
        @Nullable Instant transmittedAt) {

    public enum Direction {
        OUTBOUND,
        INBOUND
    }

    @Override
    public String toString() {
        return "CommandHistoryEntry[id=" + id
                + ", tenantId=" + tenantId
                + ", deviceId=" + deviceId
                + ", protocol=" + protocol
                + ", direction=" + direction
                + ", status=" + status
                + ", occurredAt=" + occurredAt
                + "]";
    }
}