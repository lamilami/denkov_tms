-- Web: бележки към мърчанта (заданието, екран "Мърчанти") и търсене по име.
ALTER TABLE merchant ADD COLUMN notes TEXT;

CREATE INDEX merchant_org_name_idx ON merchant (organization_id, lower(name));
CREATE INDEX terminal_profile_idx ON terminal (processor_profile_id);
