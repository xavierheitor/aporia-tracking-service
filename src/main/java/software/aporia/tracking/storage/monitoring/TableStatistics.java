package software.aporia.tracking.storage.monitoring;

/**
 * Fotografia das estatísticas de armazenamento de uma tabela PostgreSQL.
 *
 * <p>
 * Os tamanhos são expressos em bytes e as quantidades de registros são estimativas fornecidas pelas estatísticas do
 * PostgreSQL.
 * </p>
 *
 * @param dataBytes     espaço ocupado pelos dados e estruturas auxiliares
 * @param indexBytes    espaço ocupado pelos índices da tabela
 * @param totalBytes    espaço total ocupado pela tabela
 * @param estimatedRows quantidade estimada de registros vivos
 * @param deadRows      quantidade estimada de registros mortos
 */
public record TableStatistics(
        long dataBytes,
        long indexBytes,
        long totalBytes,
        long estimatedRows,
        long deadRows) {
}
