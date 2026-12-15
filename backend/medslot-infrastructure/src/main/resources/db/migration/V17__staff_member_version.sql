ALTER TABLE staff_member ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK (version > 0);
