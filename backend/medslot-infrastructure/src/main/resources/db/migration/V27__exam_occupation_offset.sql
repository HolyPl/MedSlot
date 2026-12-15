CREATE TABLE exam_occupation_offset (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    resource_kind varchar(16) NOT NULL CHECK (resource_kind IN ('EQUIPMENT','STAFF','ROOM','PATIENT')),
    before_seconds integer NOT NULL CHECK (before_seconds >= 0),
    after_seconds integer NOT NULL CHECK (after_seconds >= 0),
    PRIMARY KEY(tenant_id,exam_item_id,resource_kind),
    FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id)
);
