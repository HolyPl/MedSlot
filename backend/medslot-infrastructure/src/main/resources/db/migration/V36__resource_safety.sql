ALTER TABLE equipment ADD COLUMN operating_status varchar(24) NOT NULL DEFAULT 'AVAILABLE'
    CHECK (operating_status IN ('AVAILABLE','UNAVAILABLE','MAINTENANCE','RECOVERY_PENDING'));
ALTER TABLE exam_room ADD COLUMN operating_status varchar(24) NOT NULL DEFAULT 'AVAILABLE'
    CHECK (operating_status IN ('AVAILABLE','UNAVAILABLE','MAINTENANCE','RECOVERY_PENDING'));
ALTER TABLE staff_resource ADD COLUMN operating_status varchar(24) NOT NULL DEFAULT 'AVAILABLE'
    CHECK (operating_status IN ('AVAILABLE','UNAVAILABLE','MAINTENANCE','RECOVERY_PENDING'));
CREATE TABLE resource_maintenance (
    id uuid NOT NULL,
    tenant_id uuid NOT NULL,
    resource_kind varchar(16) NOT NULL CHECK (resource_kind IN ('EQUIPMENT','ROOM','STAFF')),
    resource_id uuid NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL CHECK (starts_at < ends_at),
    reason varchar(500) NOT NULL CHECK (length(btrim(reason))>0),
    equipment_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='EQUIPMENT' THEN resource_id END) STORED,
    room_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='ROOM' THEN resource_id END) STORED,
    staff_resource_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='STAFF' THEN resource_id END) STORED,
    PRIMARY KEY(tenant_id,resource_kind,resource_id,id),
    FOREIGN KEY (tenant_id,equipment_id) REFERENCES equipment(tenant_id,id),
    FOREIGN KEY (tenant_id,room_id) REFERENCES exam_room(tenant_id,id),
    FOREIGN KEY (tenant_id,staff_resource_id) REFERENCES staff_resource(tenant_id,id),
    EXCLUDE USING gist (
        tenant_id WITH =,resource_kind WITH =,resource_id WITH =,
        tstzrange(starts_at,ends_at,'[)') WITH &&
    )
);
