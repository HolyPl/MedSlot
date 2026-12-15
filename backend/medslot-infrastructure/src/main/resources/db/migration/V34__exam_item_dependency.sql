CREATE TABLE exam_item_dependency (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    prerequisite_exam_item_id uuid NOT NULL,
    min_gap_seconds integer NOT NULL CHECK (min_gap_seconds >= 0),
    PRIMARY KEY (tenant_id,exam_item_id,prerequisite_exam_item_id),
    CHECK (exam_item_id <> prerequisite_exam_item_id),
    FOREIGN KEY (tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id),
    FOREIGN KEY (tenant_id,prerequisite_exam_item_id) REFERENCES exam_item(tenant_id,id)
);
CREATE INDEX exam_dependency_prerequisite_idx ON exam_item_dependency(tenant_id,prerequisite_exam_item_id);
