package software.aporia.tracking.command;

import software.aporia.tracking.protocol.suntech.FirmwareVersionRequest;

/**
 * Define a política de autorização de comandos.
 *
 * A validação sintática e a identidade do destinatário são verificadas separadamente pelo dispatcher.
 */
public final class CommandExecutionPolicy {

    public boolean permits(
            String protocol,
            String identity,
            byte[] payload,
            boolean executionAuthorized) {
        if (executionAuthorized) {
            return true;
        }

        return FirmwareVersionRequest.permits(
                protocol,
                identity,
                payload);
    }
}