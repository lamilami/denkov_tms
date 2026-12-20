-- Жизнен цикъл на терминала (склад, ремонт, брак), среда Production/Development, номер на поръчка.
--   IN_STOCK  – в склада, готов за мърчант (нов или ремонтиран)
--   IN_REPAIR – в ремонт
--   DAMAGED   – повреден, не се ремонтира (може да се върне в склада)
--   ACTIVE    – при мърчант; BLOCKED – блокиран; RETIRED – изведен от употреба (окончателно)
ALTER TABLE terminal DROP CONSTRAINT terminal_status_check;
ALTER TABLE terminal ADD CONSTRAINT terminal_status_check
    CHECK (status IN ('IN_STOCK', 'IN_REPAIR', 'DAMAGED', 'ACTIVE', 'BLOCKED', 'RETIRED'));

ALTER TABLE terminal
    ADD COLUMN environment    TEXT NOT NULL DEFAULT 'PRODUCTION' CHECK (environment IN ('PRODUCTION', 'DEVELOPMENT')),
    ADD COLUMN purchase_order TEXT,
    ADD COLUMN notes          TEXT;

-- Development файл никога не се предлага на Production терминал.
ALTER TABLE package_file
    ADD COLUMN environment TEXT NOT NULL DEFAULT 'PRODUCTION' CHECK (environment IN ('PRODUCTION', 'DEVELOPMENT'));

CREATE INDEX terminal_status_idx ON terminal (organization_id, status);
