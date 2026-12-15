CREATE TABLE exam_rule_snapshot (
 tenant_id uuid NOT NULL,
 id uuid NOT NULL,
 exam_item_id uuid NOT NULL,
 source_version bigint NOT NULL CHECK(source_version>0),
 format_version integer NOT NULL CHECK(format_version=1),
 payload jsonb NOT NULL CHECK(jsonb_typeof(payload)='object'),
 digest varchar(64) NOT NULL CHECK(digest ~ '^[0-9a-f]{64}$'),
 published_by uuid NOT NULL,
 effective_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 change_reason varchar(500) NOT NULL CHECK(length(btrim(change_reason))>0),
 PRIMARY KEY(tenant_id,id),
 UNIQUE(tenant_id,exam_item_id,source_version),
 UNIQUE(tenant_id,id,exam_item_id),
 FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id),
 FOREIGN KEY(tenant_id,published_by) REFERENCES principal(tenant_id,id)
);
CREATE TABLE exam_order (
 tenant_id uuid NOT NULL,
 id uuid NOT NULL,
 patient_id uuid NOT NULL,
 created_by uuid NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,id),
 FOREIGN KEY(tenant_id,patient_id) REFERENCES patient(tenant_id,id),
 FOREIGN KEY(tenant_id,created_by) REFERENCES principal(tenant_id,id)
);
CREATE TABLE exam_order_item (
 tenant_id uuid NOT NULL,
 order_id uuid NOT NULL,
 id uuid NOT NULL,
 exam_item_id uuid NOT NULL,
 PRIMARY KEY(tenant_id,order_id,id),
 UNIQUE(tenant_id,order_id,id,exam_item_id),
 FOREIGN KEY(tenant_id,order_id) REFERENCES exam_order(tenant_id,id),
 FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id)
);
CREATE TABLE exam_order_revision (
 tenant_id uuid NOT NULL,
 order_id uuid NOT NULL,
 revision bigint NOT NULL CHECK(revision>0),
 created_by uuid NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,order_id,revision),
 FOREIGN KEY(tenant_id,order_id) REFERENCES exam_order(tenant_id,id),
 FOREIGN KEY(tenant_id,created_by) REFERENCES principal(tenant_id,id)
);
CREATE TABLE exam_order_rule_binding (
 tenant_id uuid NOT NULL,
 order_id uuid NOT NULL,
 revision bigint NOT NULL,
 item_id uuid NOT NULL,
 exam_item_id uuid NOT NULL,
 rule_ref uuid NOT NULL,
 PRIMARY KEY(tenant_id,order_id,revision,item_id),
 FOREIGN KEY(tenant_id,order_id,revision) REFERENCES exam_order_revision(tenant_id,order_id,revision),
 FOREIGN KEY(tenant_id,order_id,item_id,exam_item_id) REFERENCES exam_order_item(tenant_id,order_id,id,exam_item_id),
 FOREIGN KEY(tenant_id,rule_ref,exam_item_id) REFERENCES exam_rule_snapshot(tenant_id,id,exam_item_id)
);
CREATE TABLE exam_order_dependency (
 tenant_id uuid NOT NULL,
 order_id uuid NOT NULL,
 revision bigint NOT NULL,
 item_id uuid NOT NULL,
 prerequisite_item_id uuid NOT NULL CHECK(item_id<>prerequisite_item_id),
 min_gap_seconds integer NOT NULL CHECK(min_gap_seconds>=0),
 PRIMARY KEY(tenant_id,order_id,revision,item_id,prerequisite_item_id),
 FOREIGN KEY(tenant_id,order_id,revision,item_id) REFERENCES exam_order_rule_binding(tenant_id,order_id,revision,item_id),
 FOREIGN KEY(tenant_id,order_id,revision,prerequisite_item_id) REFERENCES exam_order_rule_binding(tenant_id,order_id,revision,item_id)
);
-- Append-only history. New versions are rows; no ordinary update/delete can erase medical task identities.
CREATE FUNCTION protect_exam_order_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'immutable exam rule/order history' USING ERRCODE='23514'; END $$;
CREATE TRIGGER immutable_exam_rule BEFORE UPDATE OR DELETE ON exam_rule_snapshot FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();
CREATE TRIGGER immutable_exam_order BEFORE UPDATE OR DELETE ON exam_order FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();
CREATE TRIGGER immutable_exam_order_item BEFORE UPDATE OR DELETE ON exam_order_item FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();
CREATE TRIGGER immutable_exam_revision BEFORE UPDATE OR DELETE ON exam_order_revision FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();
CREATE TRIGGER immutable_exam_binding BEFORE UPDATE OR DELETE ON exam_order_rule_binding FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();
CREATE TRIGGER immutable_exam_dependency BEFORE UPDATE OR DELETE ON exam_order_dependency FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();
