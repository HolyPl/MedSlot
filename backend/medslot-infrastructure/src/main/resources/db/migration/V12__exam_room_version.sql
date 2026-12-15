ALTER TABLE exam_room ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK (version > 0);
