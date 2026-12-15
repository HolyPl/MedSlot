CREATE TABLE exam_item (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant(id),
    code varchar(32) NOT NULL CHECK (code ~ '^[a-z][a-z0-9-]{1,31}$'),
    name varchar(120) NOT NULL CHECK (length(btrim(name)) > 0),
    category_code varchar(32) NOT NULL CHECK (category_code ~ '^[a-z][a-z0-9-]{1,31}$'),
    description varchar(2000) NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    UNIQUE (tenant_id, code),
    UNIQUE (tenant_id, id)
);
