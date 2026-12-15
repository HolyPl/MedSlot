CREATE TABLE exam_resource_requirement (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    room_quantity integer NOT NULL CHECK (room_quantity BETWEEN 0 AND 100),
    PRIMARY KEY(tenant_id,exam_item_id),
    FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id)
);
CREATE TABLE exam_equipment_need (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    capability_code varchar(32) NOT NULL CHECK (capability_code ~ '^[a-z][a-z0-9-]{1,31}$'),
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 100),
    PRIMARY KEY(tenant_id,exam_item_id,capability_code),
    FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_resource_requirement(tenant_id,exam_item_id)
);
CREATE TABLE exam_staff_need (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    kind varchar(16) NOT NULL CHECK (kind IN ('DOCTOR','TECHNICIAN')),
    quantity integer NOT NULL CHECK (quantity BETWEEN 1 AND 100),
    PRIMARY KEY(tenant_id,exam_item_id,kind),
    FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_resource_requirement(tenant_id,exam_item_id)
);
