-- Организации: данни за контакт и възможност за спиране (потребителите на спряна организация не могат да влизат).
ALTER TABLE organization
    ADD COLUMN contact_name  TEXT,
    ADD COLUMN contact_phone TEXT,
    ADD COLUMN contact_email TEXT,
    ADD COLUMN address       TEXT,
    ADD COLUMN notes         TEXT,
    ADD COLUMN enabled       BOOLEAN     NOT NULL DEFAULT TRUE,
    ADD COLUMN updated_at    TIMESTAMPTZ NOT NULL DEFAULT now();

CREATE UNIQUE INDEX organization_name_lower_idx ON organization (lower(name));

-- Всеки мърчант има поне една локация: при един обект тя е „скрита“ – порталът я показва само при 2+ локации.
INSERT INTO location (merchant_id, name)
SELECT m.id, 'Main' FROM merchant m
WHERE NOT EXISTS (SELECT 1 FROM location l WHERE l.merchant_id = m.id);
