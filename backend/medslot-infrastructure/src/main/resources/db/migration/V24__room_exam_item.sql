CREATE TABLE room_exam_item (
    tenant_id uuid NOT NULL,
    room_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    PRIMARY KEY (tenant_id, room_id, exam_item_id),
    FOREIGN KEY (tenant_id, room_id) REFERENCES exam_room(tenant_id, id),
    FOREIGN KEY (tenant_id, exam_item_id) REFERENCES exam_item(tenant_id, id)
);
CREATE INDEX room_exam_item_reverse_idx ON room_exam_item(tenant_id,exam_item_id);
