CREATE TABLE exam_resource_policy (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    PRIMARY KEY(tenant_id,exam_item_id),
    FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id)
);
CREATE TABLE exam_resource_combination (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    id uuid NOT NULL,
    PRIMARY KEY(tenant_id,exam_item_id,id),
    FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_resource_policy(tenant_id,exam_item_id)
);
CREATE TABLE exam_combination_equipment (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    combination_id uuid NOT NULL,
    resource_id uuid NOT NULL,
    PRIMARY KEY(tenant_id,exam_item_id,combination_id,resource_id),
    FOREIGN KEY(tenant_id,exam_item_id,combination_id) REFERENCES exam_resource_combination(tenant_id,exam_item_id,id) ON DELETE CASCADE,
    FOREIGN KEY(tenant_id,resource_id) REFERENCES equipment(tenant_id,id)
);
CREATE TABLE exam_combination_staff (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    combination_id uuid NOT NULL,
    resource_id uuid NOT NULL,
    PRIMARY KEY(tenant_id,exam_item_id,combination_id,resource_id),
    FOREIGN KEY(tenant_id,exam_item_id,combination_id) REFERENCES exam_resource_combination(tenant_id,exam_item_id,id) ON DELETE CASCADE,
    FOREIGN KEY(tenant_id,resource_id) REFERENCES staff_resource(tenant_id,id)
);
CREATE TABLE exam_combination_room (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    combination_id uuid NOT NULL,
    resource_id uuid NOT NULL,
    PRIMARY KEY(tenant_id,exam_item_id,combination_id,resource_id),
    FOREIGN KEY(tenant_id,exam_item_id,combination_id) REFERENCES exam_resource_combination(tenant_id,exam_item_id,id) ON DELETE CASCADE,
    FOREIGN KEY(tenant_id,resource_id) REFERENCES exam_room(tenant_id,id)
);
CREATE TABLE exam_policy_substitution (
    tenant_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    combination_id uuid NOT NULL,
    resource_kind varchar(16) NOT NULL CHECK(resource_kind IN ('EQUIPMENT','STAFF')),
    source_id uuid NOT NULL,
    target_id uuid NOT NULL CHECK(source_id<>target_id),
    source_equipment_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='EQUIPMENT' THEN source_id END) STORED,
    target_equipment_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='EQUIPMENT' THEN target_id END) STORED,
    source_staff_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='STAFF' THEN source_id END) STORED,
    target_staff_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='STAFF' THEN target_id END) STORED,
    PRIMARY KEY(tenant_id,exam_item_id,combination_id,resource_kind,source_id,target_id),
    FOREIGN KEY(tenant_id,exam_item_id,combination_id) REFERENCES exam_resource_combination(tenant_id,exam_item_id,id) ON DELETE CASCADE,
    FOREIGN KEY(tenant_id,source_equipment_id) REFERENCES equipment(tenant_id,id),
    FOREIGN KEY(tenant_id,target_equipment_id) REFERENCES equipment(tenant_id,id),
    FOREIGN KEY(tenant_id,source_staff_id) REFERENCES staff_resource(tenant_id,id),
    FOREIGN KEY(tenant_id,target_staff_id) REFERENCES staff_resource(tenant_id,id)
);
