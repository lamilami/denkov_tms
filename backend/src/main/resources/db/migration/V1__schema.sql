-- TMS за BlueServ – основна схема (15 таблици от заданието + 2 помощни).
-- Всички часове са timestamptz (UTC). Пощенски код и адрес са свободен текст.

CREATE TABLE organization (
    id          BIGSERIAL PRIMARY KEY,
    name        TEXT        NOT NULL UNIQUE,
    type        TEXT        NOT NULL CHECK (type IN ('DATECS', 'DISTRIBUTOR')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE app_user (
    id                     BIGSERIAL PRIMARY KEY,
    organization_id        BIGINT      NOT NULL REFERENCES organization (id),
    username               TEXT        NOT NULL UNIQUE,
    email                  TEXT,
    password_hash          TEXT        NOT NULL,             -- Argon2id
    role                   TEXT        NOT NULL CHECK (role IN ('ADMIN', 'FILE_OPERATOR', 'SUPPORT', 'MERCHANT_MANAGER', 'VIEWER')),
    totp_secret_encrypted  BYTEA,                            -- AES-256-GCM
    failed_logins          INT         NOT NULL DEFAULT 0,
    locked_until           TIMESTAMPTZ,
    enabled                BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE merchant (
    id               BIGSERIAL PRIMARY KEY,
    organization_id  BIGINT        NOT NULL REFERENCES organization (id),
    mid              TEXT          NOT NULL,
    name             TEXT          NOT NULL,
    phone            TEXT,
    mcc              TEXT,
    currency_code    TEXT,
    country_code     TEXT,
    merchant_type    TEXT,
    qsr_limit        NUMERIC(12, 2),
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    UNIQUE (organization_id, mid)
);

CREATE TABLE location (
    id             BIGSERIAL PRIMARY KEY,
    merchant_id    BIGINT      NOT NULL REFERENCES merchant (id),
    name           TEXT        NOT NULL,
    address        TEXT,
    city           TEXT,
    state          TEXT,
    postal_code    TEXT,
    timezone       TEXT,
    receipt_line1  TEXT,
    receipt_line2  TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (merchant_id, name)
);

CREATE TABLE processor_profile (
    id               BIGSERIAL PRIMARY KEY,
    organization_id  BIGINT REFERENCES organization (id),   -- NULL = общ шаблон
    processor        TEXT        NOT NULL CHECK (processor IN ('TSYS', 'FISERV')),
    fiserv_project   TEXT CHECK (fiserv_project IN ('RDA059', 'RDA068', 'RDA074', 'RDA075')),
    name             TEXT        NOT NULL UNIQUE,
    config           JSONB       NOT NULL DEFAULT '{}'::jsonb,  -- общите полета на processorConfig (без тайни)
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE terminal (
    id                      BIGSERIAL PRIMARY KEY,
    sn                      TEXT        NOT NULL UNIQUE,
    organization_id         BIGINT      NOT NULL REFERENCES organization (id),
    location_id             BIGINT REFERENCES location (id),
    processor_profile_id    BIGINT REFERENCES processor_profile (id),
    model                   TEXT,
    processor               TEXT CHECK (processor IN ('TSYS', 'FISERV')),
    fiserv_project          TEXT CHECK (fiserv_project IN ('RDA059', 'RDA068', 'RDA074', 'RDA075')),
    tid                     TEXT,
    processor_config        JSONB       NOT NULL DEFAULT '{}'::jsonb,  -- собствени стойности на терминала (без тайни)
    status                  TEXT        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'BLOCKED', 'RETIRED')),
    heartbeat_interval_min  INT         NOT NULL DEFAULT 15 CHECK (heartbeat_interval_min BETWEEN 1 AND 1440),
    last_seen_at            TIMESTAMPTZ,
    last_ip                 TEXT,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX terminal_location_idx ON terminal (location_id);
CREATE INDEX terminal_org_idx ON terminal (organization_id);

CREATE TABLE terminal_secret (
    terminal_id      BIGINT      NOT NULL REFERENCES terminal (id) ON DELETE CASCADE,
    kind             TEXT        NOT NULL CHECK (kind IN ('TSYS_AUTH_CODE', 'TSYS_FACTOR1', 'TSYS_FACTOR2', 'FISERV_DID', 'TSYS_GENKEY')),
    value_encrypted  BYTEA       NOT NULL,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (terminal_id, kind)
);

CREATE TABLE terminal_versions (
    terminal_id  BIGINT PRIMARY KEY REFERENCES terminal (id) ON DELETE CASCADE,
    apk          TEXT,
    app          TEXT,
    firmware     TEXT,
    android      TEXT,
    pinpad       TEXT,
    cemv         TEXT,
    clemv        TEXT,
    cpakey       TEXT,
    clakey       TEXT,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Heartbeat: дялове по месеци, пазят се 90 дни (виж HeartbeatPartitionJob).
CREATE TABLE heartbeat (
    id            BIGSERIAL,
    terminal_id   BIGINT      NOT NULL REFERENCES terminal (id) ON DELETE CASCADE,
    received_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    battery       INT,
    charging      BOOLEAN,
    comm_type     TEXT,
    last_stan     TEXT,
    last_txn_at   TIMESTAMPTZ,
    payload_hash  TEXT        NOT NULL,
    payload       JSONB       NOT NULL,
    PRIMARY KEY (id, received_at)
) PARTITION BY RANGE (received_at);
CREATE INDEX heartbeat_terminal_idx ON heartbeat (terminal_id, received_at DESC);

CREATE TABLE package_file (
    id              BIGSERIAL PRIMARY KEY,
    app_identifier  TEXT        NOT NULL CHECK (app_identifier IN ('APK', 'FR', 'PINPAD', 'CEMV', 'CLEMV', 'CPAKEY', 'CLAKEY')),
    version         TEXT        NOT NULL,
    size            BIGINT      NOT NULL,
    md5             TEXT        NOT NULL,
    sha256          TEXT        NOT NULL,
    storage_path    TEXT        NOT NULL,
    original_name   TEXT,
    status          TEXT        NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    notes           TEXT,
    created_by      BIGINT REFERENCES app_user (id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at    TIMESTAMPTZ,
    UNIQUE (app_identifier, version)
);

CREATE TABLE campaign (
    id               BIGSERIAL PRIMARY KEY,
    name             TEXT        NOT NULL UNIQUE,
    package_file_id  BIGINT      NOT NULL REFERENCES package_file (id),
    -- {"all":true} или {"organizationIds":[..],"models":[..],"processors":[..],"sns":[..]} (критериите са с И)
    target           JSONB       NOT NULL,
    starts_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    status           TEXT        NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'ACTIVE', 'PAUSED', 'CANCELLED', 'COMPLETED')),
    created_by       BIGINT REFERENCES app_user (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE terminal_update (
    campaign_id    BIGINT      NOT NULL REFERENCES campaign (id),
    terminal_id    BIGINT      NOT NULL REFERENCES terminal (id) ON DELETE CASCADE,
    state          TEXT        NOT NULL CHECK (state IN ('OFFERED', 'DOWNLOADED', 'SUCC', 'FAIL')),
    offered_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    downloaded_at  TIMESTAMPTZ,
    finished_at    TIMESTAMPTZ,
    up_duration    INT,
    description    TEXT,            -- "desc" от upResult
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (campaign_id, terminal_id)
);
CREATE INDEX terminal_update_terminal_idx ON terminal_update (terminal_id);

CREATE TABLE rkl_request (
    id            TEXT PRIMARY KEY,  -- = rklRequestId
    terminal_id   BIGINT      NOT NULL REFERENCES terminal (id) ON DELETE CASCADE,
    requested_by  BIGINT REFERENCES app_user (id),
    status        TEXT        NOT NULL DEFAULT 'PENDING'
                  CHECK (status IN ('PENDING', 'IN_PROGRESS', 'SUCCESS', 'TIMEOUT', 'ERROR', 'NO_PKI', 'INTERRUPTED')),
    error_code    TEXT,
    error_text    TEXT,
    attempts      INT         NOT NULL DEFAULT 0,   -- колко пъти autoRkl е изпратен в checkVer
    sent_at       TIMESTAMPTZ,
    reported_at   TIMESTAMPTZ,                       -- първи отчет от heartbeat
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX rkl_request_terminal_idx ON rkl_request (terminal_id, created_at DESC);

CREATE TABLE app_lock (
    terminal_id      BIGINT PRIMARY KEY REFERENCES terminal (id) ON DELETE CASCADE,
    hash             TEXT,
    salt             TEXT,
    iterations       INT,
    version          INT         NOT NULL DEFAULT 0,
    must_change      BOOLEAN     NOT NULL DEFAULT FALSE,
    temp_expires_at  TIMESTAMPTZ,
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by       BIGINT REFERENCES app_user (id)
);

CREATE TABLE audit_log (
    id               BIGSERIAL PRIMARY KEY,
    at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    user_id          BIGINT REFERENCES app_user (id),
    organization_id  BIGINT REFERENCES organization (id),
    action           TEXT        NOT NULL,
    entity_type      TEXT        NOT NULL,
    entity_id        TEXT,
    old_value        JSONB,      -- без тайни
    new_value        JSONB,      -- без тайни
    reason           TEXT,
    source_ip        TEXT
);
CREATE INDEX audit_log_at_idx ON audit_log (at DESC);
CREATE INDEX audit_log_entity_idx ON audit_log (entity_type, entity_id);

-- ---- Помощни таблици ----

-- Токен за appDownURL: издава се за (терминал, файл), валиден 24 ч.; позволява Range заявки за възобновяване.
CREATE TABLE download_token (
    token            TEXT PRIMARY KEY,
    terminal_id      BIGINT      NOT NULL REFERENCES terminal (id) ON DELETE CASCADE,
    package_file_id  BIGINT      NOT NULL REFERENCES package_file (id),
    campaign_id      BIGINT REFERENCES campaign (id),
    expires_at       TIMESTAMPTZ NOT NULL,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    first_used_at    TIMESTAMPTZ,
    completed_at     TIMESTAMPTZ
);
CREATE INDEX download_token_lookup_idx ON download_token (terminal_id, package_file_id, expires_at DESC);

-- Сурови отчети от zenData.
CREATE TABLE terminal_report (
    id           BIGSERIAL PRIMARY KEY,
    terminal_id  BIGINT REFERENCES terminal (id) ON DELETE SET NULL,
    sn           TEXT,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    data         TEXT        NOT NULL
);

-- ---- Дялове на heartbeat ----

CREATE FUNCTION tms_ensure_heartbeat_partition(p_month DATE) RETURNS VOID
LANGUAGE plpgsql AS $$
DECLARE
    start_ts TIMESTAMPTZ := date_trunc('month', p_month::timestamp) AT TIME ZONE 'UTC';
    end_ts   TIMESTAMPTZ := (date_trunc('month', p_month::timestamp) + INTERVAL '1 month') AT TIME ZONE 'UTC';
    part     TEXT        := 'heartbeat_y' || to_char(p_month, 'YYYY') || 'm' || to_char(p_month, 'MM');
BEGIN
    EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF heartbeat FOR VALUES FROM (%L) TO (%L)',
                   part, start_ts, end_ts);
END $$;

-- Изтрива месечните дялове, които са изцяло по-стари от p_keep_days. Връща броя изтрити.
CREATE FUNCTION tms_drop_old_heartbeat_partitions(p_keep_days INT) RETURNS INT
LANGUAGE plpgsql AS $$
DECLARE
    r       RECORD;
    m_start DATE;
    dropped INT := 0;
BEGIN
    FOR r IN
        SELECT c.relname
        FROM pg_inherits i
                 JOIN pg_class c ON c.oid = i.inhrelid
                 JOIN pg_class p ON p.oid = i.inhparent
        WHERE p.relname = 'heartbeat' AND c.relname ~ '^heartbeat_y[0-9]{4}m[0-9]{2}$'
    LOOP
        m_start := to_date(substr(r.relname, 12, 4) || substr(r.relname, 17, 2), 'YYYYMM');
        IF (m_start + INTERVAL '1 month') AT TIME ZONE 'UTC' < now() - make_interval(days => p_keep_days) THEN
            EXECUTE format('DROP TABLE %I', r.relname);
            dropped := dropped + 1;
        END IF;
    END LOOP;
    RETURN dropped;
END $$;

SELECT tms_ensure_heartbeat_partition((now() AT TIME ZONE 'UTC')::date);
SELECT tms_ensure_heartbeat_partition(((now() AT TIME ZONE 'UTC') + INTERVAL '1 month')::date);
SELECT tms_ensure_heartbeat_partition(((now() AT TIME ZONE 'UTC') + INTERVAL '2 month')::date);
