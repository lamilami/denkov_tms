-- Каталог с модели терминали (Администрация → Models). Терминалите, файловете и кампаниите ползват името от каталога,
-- за да няма „DX8000“ и „dx-8000“ едновременно – важно за фърмуера, който се насочва по модел.
CREATE TABLE terminal_model (
    id           BIGSERIAL PRIMARY KEY,
    name         TEXT        NOT NULL,
    manufacturer TEXT,
    device_type  TEXT        NOT NULL DEFAULT 'ANDROID' CHECK (device_type IN ('ANDROID', 'NON_ANDROID')),
    description  TEXT,
    enabled      BOOLEAN     NOT NULL DEFAULT TRUE,   -- неактивен: остава за съществуващите терминали, не се предлага за нови
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX terminal_model_name_idx ON terminal_model (lower(name));

-- Всички модели, които вече се срещат – в терминалите, във файловете и в групите на кампаниите.
INSERT INTO terminal_model (name, manufacturer)
SELECT DISTINCT ON (lower(name)) name, 'Datecs'
FROM (
    SELECT trim(model) AS name FROM terminal WHERE model IS NOT NULL AND trim(model) <> ''
    UNION ALL
    SELECT trim(m) FROM package_file, jsonb_array_elements_text(models) AS m
    UNION ALL
    SELECT trim(m) FROM campaign, jsonb_array_elements_text(COALESCE(target -> 'models', '[]'::jsonb)) AS m
) AS used
WHERE name <> ''
ORDER BY lower(name), name;
