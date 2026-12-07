-- Permite encerrar a espera após receber uma resposta
-- sem estabelecer correlação com um comando específico.

ALTER TABLE device_commands
    DROP CONSTRAINT ck_device_commands_status;

ALTER TABLE device_commands
    ADD CONSTRAINT ck_device_commands_status
    CHECK (
        status IN (
            'queued',
            'sending',
            'transmitting',
            'sent',
            'responded',
            'response_received',
            'timeout',
            'delivery_failed',
            'delivery_unknown',
            'cancelled'
        )
    );