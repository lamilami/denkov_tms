-- Web вход (Етап 2): TOTP без повторна употреба на код, смяна на паролата при първи вход, последен вход.
ALTER TABLE app_user
    ADD COLUMN totp_last_step        BIGINT,                            -- последната приета 30-секундна стъпка
    ADD COLUMN must_change_password  BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN last_login_at         TIMESTAMPTZ;

-- Потребителското име е без значение от главни/малки букви.
CREATE UNIQUE INDEX app_user_username_lower_idx ON app_user (lower(username));

CREATE INDEX audit_log_org_at_idx ON audit_log (organization_id, at DESC);
