CREATE TABLE room_equipment (
    tenant_id uuid NOT NULL,
    room_id uuid NOT NULL,
    equipment_id uuid NOT NULL,
    PRIMARY KEY (tenant_id, room_id, equipment_id),
    FOREIGN KEY (tenant_id, room_id) REFERENCES exam_room(tenant_id, id),
    FOREIGN KEY (tenant_id, equipment_id) REFERENCES equipment(tenant_id, id)
);
CREATE INDEX room_equipment_reverse_idx ON room_equipment(tenant_id,equipment_id);
