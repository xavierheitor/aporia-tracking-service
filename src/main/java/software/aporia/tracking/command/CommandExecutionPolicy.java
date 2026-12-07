package software.aporia.tracking.command;

import software.aporia.tracking.protocol.suntech.FirmwareVersionRequest;

/**
 * Exige autorização da solicitação sem interpretar o tipo ou o significado do comando.
 * A validação de sintaxe, protocolo e destinatário pertence ao dispatcher.
 * A consulta de firmware mantém a dispensa de autorização individual do contrato existente.
 */
public final class CommandExecutionPolicy {

    /**
     * Libera qualquer comando autorizado, sem catálogo ou classificação de operações.
     *
     * @param protocol protocolo do comando
     * @param identity identidade da sessão
     * @param payload bytes normalizados
     * @param executionAuthorized autorização individual persistida pelo solicitante habilitado
     * @return verdadeiro para solicitação autorizada ou para a consulta de firmware já permitida
     */
    public boolean permits(String protocol, String identity, byte[] payload, boolean executionAuthorized) {
        return executionAuthorized || FirmwareVersionRequest.permits(protocol, identity, payload);
    }
}
