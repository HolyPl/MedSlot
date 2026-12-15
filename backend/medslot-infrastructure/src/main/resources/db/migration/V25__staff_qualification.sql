CREATE TABLE staff_exam_qualification (
    tenant_id uuid NOT NULL,
    resource_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    PRIMARY KEY (tenant_id,resource_id,exam_item_id),
    FOREIGN KEY (tenant_id,resource_id) REFERENCES staff_resource(tenant_id,id),
    FOREIGN KEY (tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id)
);
CREATE TABLE staff_equipment_qualification (
    tenant_id uuid NOT NULL,
    resource_id uuid NOT NULL,
    equipment_id uuid NOT NULL,
    PRIMARY KEY (tenant_id,resource_id,equipment_id),
    FOREIGN KEY (tenant_id,resource_id) REFERENCES staff_resource(tenant_id,id),
    FOREIGN KEY (tenant_id,equipment_id) REFERENCES equipment(tenant_id,id)
);
