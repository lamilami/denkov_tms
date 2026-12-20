-- Файлове: за кои модели е файлът ([] = за всички). Пази от фърмуер за грешен модел.
ALTER TABLE package_file ADD COLUMN models JSONB NOT NULL DEFAULT '[]'::jsonb;

-- Кампании: ред на инсталиране (appInfos.priority, 1 = първи), бележки, кога е приключила.
ALTER TABLE campaign
    ADD COLUMN priority    INT NOT NULL DEFAULT 1 CHECK (priority BETWEEN 1 AND 99),
    ADD COLUMN notes       TEXT,
    ADD COLUMN finished_at TIMESTAMPTZ;

CREATE INDEX campaign_status_idx ON campaign (status);
CREATE INDEX terminal_update_finished_idx ON terminal_update (finished_at DESC);
