CREATE TABLE exam_booking_policy (
 tenant_id uuid NOT NULL, exam_item_id uuid NOT NULL,
 zone_id varchar(100) NOT NULL,
 first_date date NOT NULL, last_date date NOT NULL CHECK(last_date>=first_date),
 min_lead_seconds integer NOT NULL CHECK(min_lead_seconds>=0),
 max_lead_seconds integer NOT NULL CHECK(max_lead_seconds>=min_lead_seconds),
 cancellation_allowed boolean NOT NULL, cancellation_notice_seconds integer NOT NULL CHECK(cancellation_notice_seconds>=0),
 reschedule_allowed boolean NOT NULL, reschedule_notice_seconds integer NOT NULL CHECK(reschedule_notice_seconds>=0),
 waitlist_allowed boolean NOT NULL, existing_booking_waitlist_allowed boolean NOT NULL,
 invitation_ttl_seconds integer NOT NULL CHECK(invitation_ttl_seconds>0),
 waitlist_notice_seconds integer NOT NULL CHECK(waitlist_notice_seconds>=0),
 waitlist_order varchar(40) NOT NULL CHECK(waitlist_order IN ('REGISTRATION_ORDER','AUTHORIZED_PRIORITY_THEN_REGISTRATION')),
 PRIMARY KEY(tenant_id,exam_item_id),
 FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id)
);
ALTER TABLE exam_rule_snapshot DROP CONSTRAINT exam_rule_snapshot_format_version_check;
ALTER TABLE exam_rule_snapshot ADD CONSTRAINT exam_rule_snapshot_format_version_check CHECK(format_version IN (1,2));

CREATE TABLE resource_capacity_unit (
 tenant_id uuid NOT NULL, resource_kind varchar(16) NOT NULL CHECK(resource_kind IN ('EQUIPMENT','ROOM','STAFF')),
 resource_id uuid NOT NULL, id uuid NOT NULL, unit_index integer NOT NULL CHECK(unit_index BETWEEN 1 AND 100),
 equipment_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='EQUIPMENT' THEN resource_id END) STORED,
 room_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='ROOM' THEN resource_id END) STORED,
 staff_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='STAFF' THEN resource_id END) STORED,
 PRIMARY KEY(tenant_id,id), UNIQUE(tenant_id,resource_kind,resource_id,unit_index),
 UNIQUE(tenant_id,resource_kind,resource_id,id),
 CHECK(resource_kind<>'STAFF' OR unit_index=1),
 FOREIGN KEY(tenant_id,equipment_id) REFERENCES equipment(tenant_id,id),
 FOREIGN KEY(tenant_id,room_id) REFERENCES exam_room(tenant_id,id),
 FOREIGN KEY(tenant_id,staff_id) REFERENCES staff_resource(tenant_id,id)
);
-- Preserve the original physical ID as the first exclusive unit. No deletion or renumbering of committed identities.
INSERT INTO resource_capacity_unit(tenant_id,resource_kind,resource_id,id,unit_index)
 SELECT tenant_id,'EQUIPMENT',id,id,1 FROM equipment UNION ALL
 SELECT tenant_id,'ROOM',id,id,1 FROM exam_room UNION ALL
 SELECT tenant_id,'STAFF',id,id,1 FROM staff_resource;
CREATE FUNCTION initialize_resource_capacity_unit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 -- Qualified table inserts can arrive with a different connection search_path, including during upgrades.
 EXECUTE format('INSERT INTO %I.resource_capacity_unit(tenant_id,resource_kind,resource_id,id,unit_index) VALUES($1,$2,$3,$4,1)',TG_TABLE_SCHEMA)
 USING NEW.tenant_id,TG_ARGV[0],NEW.id,NEW.id;
 RETURN NEW;
END $$;
CREATE TRIGGER equipment_capacity_unit AFTER INSERT ON equipment FOR EACH ROW EXECUTE FUNCTION initialize_resource_capacity_unit('EQUIPMENT');
CREATE TRIGGER room_capacity_unit AFTER INSERT ON exam_room FOR EACH ROW EXECUTE FUNCTION initialize_resource_capacity_unit('ROOM');
CREATE TRIGGER staff_capacity_unit AFTER INSERT ON staff_resource FOR EACH ROW EXECUTE FUNCTION initialize_resource_capacity_unit('STAFF');
CREATE TRIGGER immutable_capacity_unit BEFORE UPDATE OR DELETE ON resource_capacity_unit FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();

CREATE TABLE consumable_resource (
 tenant_id uuid NOT NULL, id uuid NOT NULL, department_id uuid NOT NULL,
 code varchar(32) NOT NULL CHECK(code ~ '^[a-z][a-z0-9-]{1,31}$'),
 name varchar(120) NOT NULL CHECK(length(btrim(name))>0),
 quantity_unit varchar(32) NOT NULL CHECK(length(btrim(quantity_unit))>0),
 initial_quantity integer NOT NULL CHECK(initial_quantity>=0),
 version bigint NOT NULL DEFAULT 1 CHECK(version>0),
 PRIMARY KEY(tenant_id,id), UNIQUE(tenant_id,code),
 FOREIGN KEY(tenant_id,department_id) REFERENCES department(tenant_id,id)
);
CREATE TRIGGER immutable_consumable_definition BEFORE UPDATE OR DELETE ON consumable_resource FOR EACH ROW EXECUTE FUNCTION protect_exam_order_history();
CREATE TABLE exam_consumable_need (
 tenant_id uuid NOT NULL, exam_item_id uuid NOT NULL, consumable_id uuid NOT NULL,
 quantity integer NOT NULL CHECK(quantity BETWEEN 1 AND 1000000000),
 PRIMARY KEY(tenant_id,exam_item_id,consumable_id),
 FOREIGN KEY(tenant_id,exam_item_id) REFERENCES exam_item(tenant_id,id),
 FOREIGN KEY(tenant_id,consumable_id) REFERENCES consumable_resource(tenant_id,id)
);
CREATE TABLE resource_quota_bucket (
 tenant_id uuid NOT NULL, id uuid NOT NULL,
 resource_kind varchar(16) NOT NULL CHECK(resource_kind IN ('EQUIPMENT','ROOM','STAFF','CONSUMABLE')),
 resource_id uuid NOT NULL, business_date date NOT NULL, zone_id varchar(100) NOT NULL,
 general_capacity integer NOT NULL CHECK(general_capacity BETWEEN 0 AND 1000000000),
 reserved_capacity integer NOT NULL CHECK(reserved_capacity BETWEEN 0 AND 1000000000),
 version bigint NOT NULL DEFAULT 1 CHECK(version>0),
 equipment_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='EQUIPMENT' THEN resource_id END) STORED,
 room_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='ROOM' THEN resource_id END) STORED,
 staff_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='STAFF' THEN resource_id END) STORED,
 consumable_id uuid GENERATED ALWAYS AS (CASE WHEN resource_kind='CONSUMABLE' THEN resource_id END) STORED,
 PRIMARY KEY(tenant_id,id), UNIQUE(tenant_id,resource_kind,resource_id,business_date),
 FOREIGN KEY(tenant_id,equipment_id) REFERENCES equipment(tenant_id,id),
 FOREIGN KEY(tenant_id,room_id) REFERENCES exam_room(tenant_id,id),
 FOREIGN KEY(tenant_id,staff_id) REFERENCES staff_resource(tenant_id,id),
 FOREIGN KEY(tenant_id,consumable_id) REFERENCES consumable_resource(tenant_id,id)
);
CREATE FUNCTION protect_resource_quota_definition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'quota bucket identity is permanent' USING ERRCODE='23514'; END IF;
 IF (NEW.tenant_id,NEW.id,NEW.resource_kind,NEW.resource_id,NEW.business_date,NEW.zone_id)
    IS DISTINCT FROM (OLD.tenant_id,OLD.id,OLD.resource_kind,OLD.resource_id,OLD.business_date,OLD.zone_id)
    OR NEW.general_capacity<OLD.general_capacity OR NEW.reserved_capacity<OLD.reserved_capacity OR NEW.version<>OLD.version+1 THEN
  RAISE EXCEPTION 'quota configuration cannot reset or transfer usage' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER quota_definition_guard BEFORE UPDATE OR DELETE ON resource_quota_bucket FOR EACH ROW EXECUTE FUNCTION protect_resource_quota_definition();
