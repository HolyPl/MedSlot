CREATE TABLE department (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant(id),
    code varchar(32) NOT NULL CHECK (code ~ '^[a-z][a-z0-9-]{1,31}$'),
    name varchar(120) NOT NULL CHECK (length(btrim(name)) > 0),
    UNIQUE (tenant_id, code),
    UNIQUE (tenant_id, id)
);
