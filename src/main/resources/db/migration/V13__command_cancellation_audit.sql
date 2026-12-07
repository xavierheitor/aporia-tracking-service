-- Os cancelamentos históricos permanecem sem operador conhecido.
ALTER TABLE device_commands
    ADD COLUMN cancelled_by UUID,
    ADD COLUMN cancelled_at TIMESTAMPTZ,
    ADD CONSTRAINT chk_commands_cancellation_audit CHECK (
        (cancelled_by IS NULL AND cancelled_at IS NULL)
        OR (cancelled_by IS NOT NULL AND cancelled_at IS NOT NULL AND status = 'cancelled')
    );
