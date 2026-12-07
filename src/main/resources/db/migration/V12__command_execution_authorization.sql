ALTER TABLE device_commands
    ADD COLUMN authorized_at TIMESTAMPTZ,
    ADD COLUMN authorized_by UUID;

ALTER TABLE device_commands
    ADD CONSTRAINT chk_commands_execution_authorization
    CHECK (
        (authorized_at IS NULL AND authorized_by IS NULL)
        OR
        (authorized_at IS NOT NULL AND authorized_by IS NOT NULL)
    );