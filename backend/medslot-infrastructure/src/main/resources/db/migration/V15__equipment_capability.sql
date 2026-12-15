CREATE TABLE equipment_capability (
    tenant_id uuid NOT NULL,
    equipment_id uuid NOT NULL,
    code varchar(32) NOT NULL CHECK (code ~ '^[a-z][a-z0-9-]{1,31}$'),
    PRIMARY KEY (tenant_id, equipment_id, code),
    FOREIGN KEY (tenant_id, equipment_id) REFERENCES equipment(tenant_id, id)
);
