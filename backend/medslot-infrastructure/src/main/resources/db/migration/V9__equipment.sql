CREATE TABLE equipment (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenant(id),
    department_id uuid NOT NULL,
    code varchar(32) NOT NULL CHECK (code ~ '^[a-z][a-z0-9-]{1,31}$'),
    name varchar(120) NOT NULL CHECK (length(btrim(name)) > 0),
    type_code varchar(32) NOT NULL CHECK (type_code ~ '^[a-z][a-z0-9-]{1,31}$'),
    UNIQUE (tenant_id, code),
    UNIQUE (tenant_id, id),
    FOREIGN KEY (tenant_id, department_id) REFERENCES department(tenant_id, id)
);
CREATE INDEX equipment_tenant_department_code_idx ON equipment(tenant_id, department_id, code);
