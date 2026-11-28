package software.aporia.tracking.storage.monitoring;

import java.util.Map;
import java.util.Objects;

/**
 * Fotografia imutável das estatísticas de armazenamento do banco.
 *
 * <p>
 * As estatísticas são globais, sem recorte de tenant. O tamanho do banco inclui estruturas que não pertencem às tabelas
 * operacionais monitoradas.
 * </p>
 *
 * @param databaseSizeBytes tamanho total do banco em bytes
 * @param tables            estatísticas indexadas pelo nome da tabela
 */
public record DatabaseStatisticsSnapshot(
        long databaseSizeBytes,
        Map<String, TableStatistics> tables) {

    /**
     * Copia o mapa para uma estrutura não modificável.
     *
     * @throws NullPointerException se o mapa for nulo ou contiver chaves ou valores nulos
     */
    public DatabaseStatisticsSnapshot {
        tables = Map.copyOf(
                Objects.requireNonNull(tables));
    }
}
