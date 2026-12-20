-- App Lock (tms-app-lock-backend-spec.md, draft 2).
-- Ред в app_lock = зададена парола. Няма ред = терминалът ползва паролата по подразбиране.
-- updated_by = NULL означава TERMINAL; иначе потребителят, издал временната парола.

-- Хешът преди временната парола: връща се, ако временната не е ползвана до temp_expires_at.
ALTER TABLE app_lock
    ADD COLUMN prev_hash       TEXT,
    ADD COLUMN prev_salt       TEXT,
    ADD COLUMN prev_iterations INT;

ALTER TABLE app_lock
    ALTER COLUMN hash SET NOT NULL,
    ALTER COLUMN salt SET NOT NULL,
    ALTER COLUMN iterations SET NOT NULL,
    ADD CONSTRAINT app_lock_hash_hex CHECK (hash ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT app_lock_salt_hex CHECK (salt ~ '^[0-9a-f]{32}$'),
    ADD CONSTRAINT app_lock_version_positive CHECK (version > 0);

-- Събития от saveHB (appLockEvents) – за наблюдение.
CREATE TABLE app_lock_event (
    id           BIGSERIAL PRIMARY KEY,
    terminal_id  BIGINT      NOT NULL REFERENCES terminal (id) ON DELETE CASCADE,
    at           TIMESTAMPTZ,                -- времето от терминала (NULL, ако не се разчита)
    type         TEXT        NOT NULL CHECK (type IN ('FAILED', 'LOCKOUT', 'PASSWORD_CHANGED', 'TEMP_PASSWORD_USED')),
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX app_lock_event_terminal_idx ON app_lock_event (terminal_id, received_at DESC);
