-- CSV импорт: проверка без запис → преглед → прилагане. Всеки импорт остава за проследимост.
CREATE TABLE import_job (
    id               BIGSERIAL PRIMARY KEY,
    organization_id  BIGINT      NOT NULL REFERENCES organization (id),
    created_by       BIGINT      NOT NULL REFERENCES app_user (id),
    type             TEXT        NOT NULL CHECK (type IN ('MERCHANTS', 'TERMINALS_STOCK', 'TERMINALS_ASSIGN')),
    file_name        TEXT        NOT NULL,
    columns          JSONB       NOT NULL,              -- заглавията на колоните, както са във файла
    file_redacted    TEXT        NOT NULL,              -- файлът без стойностите на тайните
    status           TEXT        NOT NULL CHECK (status IN ('VALIDATED', 'APPLYING', 'APPLIED', 'CANCELLED', 'EXPIRED')),
    total            INT         NOT NULL,
    valid            INT         NOT NULL,
    errors           INT         NOT NULL,
    applied          INT         NOT NULL DEFAULT 0,
    failed           INT         NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at      TIMESTAMPTZ,
    finished_by      BIGINT REFERENCES app_user (id)
);
CREATE INDEX import_job_org_idx ON import_job (organization_id, created_at DESC);

-- Един ред от файла. Тайните са криптирани (AES-256-GCM) и се изтриват след прилагане, отказ или изтичане (24 ч.).
CREATE TABLE import_row (
    job_id   BIGINT NOT NULL REFERENCES import_job (id) ON DELETE CASCADE,
    line_no  INT    NOT NULL,
    data     JSONB  NOT NULL,
    status   TEXT   NOT NULL CHECK (status IN ('OK', 'ERROR', 'APPLIED', 'FAILED', 'SKIPPED')),
    item     TEXT,      -- SN или MID / локация – за преглед
    action   TEXT,      -- какво ще стане / какво стана
    message  TEXT,      -- грешката
    PRIMARY KEY (job_id, line_no)
);
