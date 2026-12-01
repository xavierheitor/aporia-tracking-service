package software.aporia.tracking.command;

import software.aporia.tracking.protocol.suntech.FirmwareVersionRequest;

public final class CommandExecutionPolicy {

    private final boolean administrativeTerminalEnabled;

    public CommandExecutionPolicy(
            boolean administrativeTerminalEnabled) {
        this.administrativeTerminalEnabled = administrativeTerminalEnabled;
    }

    public boolean permits(
            String protocol,
            String identity,
            byte[] payload) {
        if (administrativeTerminalEnabled) {
            return "suntech".equals(protocol);
        }

        return FirmwareVersionRequest.permits(
                protocol,
                identity,
                payload);
    }
}