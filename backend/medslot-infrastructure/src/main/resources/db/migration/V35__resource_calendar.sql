CREATE TABLE resource_calendar (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    resource_kind varchar(16) NOT NULL CHECK (resource_kind IN ('EQUIPMENT','ROOM','STAFF')),
    resource_id uuid NOT NULL,
    local_date date NOT NULL,
    zone_id varchar(80) NOT NULL,
    equipment_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='EQUIPMENT' THEN resource_id END) STORED,
    room_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='ROOM' THEN resource_id END) STORED,
    staff_resource_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='STAFF' THEN resource_id END) STORED,
    UNIQUE (tenant_id,id),
    UNIQUE (tenant_id,resource_kind,resource_id,local_date),
    FOREIGN KEY (tenant_id,equipment_id) REFERENCES equipment(tenant_id,id),
    FOREIGN KEY (tenant_id,room_id) REFERENCES exam_room(tenant_id,id),
    FOREIGN KEY (tenant_id,staff_resource_id) REFERENCES staff_resource(tenant_id,id)
);
CREATE TABLE resource_calendar_window (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    calendar_id uuid NOT NULL,
    window_kind varchar(8) NOT NULL CHECK (window_kind IN ('OPEN','BREAK')),
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL CHECK (starts_at < ends_at),
    FOREIGN KEY (tenant_id,calendar_id) REFERENCES resource_calendar(tenant_id,id),
    EXCLUDE USING gist (
        tenant_id WITH =, calendar_id WITH =, window_kind WITH =,
        tstzrange(starts_at,ends_at,'[)') WITH &&
    )
);
