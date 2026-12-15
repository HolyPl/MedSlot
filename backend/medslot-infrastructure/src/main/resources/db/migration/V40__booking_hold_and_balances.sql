-- D-M03-01 r3 Phase II (ADR-002 limited decision ACCEPTED 2026-12-14):
-- Authoritative internal multi-item hold, unit/patient GiST exclusion, stock/quota balances and reservations,
-- idempotent operation receipts, and UTC-day occupancy versions. No actual_usage table is created here.

CREATE TABLE booking_hold (
 tenant_id uuid NOT NULL,
 id uuid NOT NULL,
 principal_id uuid NOT NULL,
 patient_id uuid NOT NULL,
 order_id uuid NOT NULL,
 order_revision bigint NOT NULL CHECK (order_revision > 0),
 plan_id uuid NOT NULL,
 plan_digest varchar(64) NOT NULL CHECK (plan_digest ~ '^[0-9a-f]{64}$'),
 canonical_plan jsonb NOT NULL CHECK (jsonb_typeof(canonical_plan) = 'object'),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
 expires_at timestamptz NOT NULL CHECK (isfinite(expires_at) AND expires_at > created_at),
 state varchar(16) NOT NULL CHECK (state IN ('HELD', 'EXPIRED')),
 version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
 released_at timestamptz CHECK (released_at IS NULL OR isfinite(released_at)),
 CHECK ((state = 'EXPIRED') = (released_at IS NOT NULL)),
 PRIMARY KEY (tenant_id, id),
 UNIQUE (tenant_id, id, patient_id, order_id, order_revision),
 UNIQUE (tenant_id, plan_id),
 FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
 FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
 FOREIGN KEY (tenant_id, order_id, order_revision) REFERENCES exam_order_revision(tenant_id, order_id, revision)
);
CREATE UNIQUE INDEX booking_hold_active_order ON booking_hold(tenant_id, order_id) WHERE state = 'HELD';
CREATE INDEX booking_hold_active_patient ON booking_hold(tenant_id, patient_id) WHERE state = 'HELD';
CREATE INDEX booking_hold_due ON booking_hold(expires_at, tenant_id, id) WHERE state = 'HELD';

CREATE TABLE hold_item (
 tenant_id uuid NOT NULL,
 hold_id uuid NOT NULL,
 item_id uuid NOT NULL,
 patient_id uuid NOT NULL,
 order_id uuid NOT NULL,
 order_revision bigint NOT NULL,
 service_start timestamptz NOT NULL CHECK (isfinite(service_start)),
 service_end timestamptz NOT NULL CHECK (isfinite(service_end) AND service_end > service_start),
 patient_span tstzrange NOT NULL CHECK (
   NOT isempty(patient_span)
   AND lower_inc(patient_span) AND NOT upper_inc(patient_span)
   AND NOT lower_inf(patient_span) AND NOT upper_inf(patient_span)
   AND isfinite(lower(patient_span)) AND isfinite(upper(patient_span))
 ),
 active boolean NOT NULL DEFAULT true,
 PRIMARY KEY (tenant_id, hold_id, item_id),
 FOREIGN KEY (tenant_id, hold_id, patient_id, order_id, order_revision)
   REFERENCES booking_hold(tenant_id, id, patient_id, order_id, order_revision),
 FOREIGN KEY (tenant_id, order_id, order_revision, item_id)
   REFERENCES exam_order_rule_binding(tenant_id, order_id, revision, item_id),
 EXCLUDE USING gist (tenant_id WITH =, patient_id WITH =, patient_span WITH &&) WHERE (active)
);
CREATE INDEX hold_item_patient_active ON hold_item(tenant_id, patient_id) WHERE active;

CREATE TABLE resource_allocation (
 tenant_id uuid NOT NULL,
 hold_id uuid NOT NULL,
 item_id uuid NOT NULL,
 resource_kind varchar(16) NOT NULL CHECK (resource_kind IN ('EQUIPMENT', 'ROOM', 'STAFF')),
 parent_id uuid NOT NULL,
 unit_id uuid NOT NULL,
 span tstzrange NOT NULL CHECK (
   NOT isempty(span)
   AND lower_inc(span) AND NOT upper_inc(span)
   AND NOT lower_inf(span) AND NOT upper_inf(span)
   AND isfinite(lower(span)) AND isfinite(upper(span))
 ),
 active boolean NOT NULL DEFAULT true,
 PRIMARY KEY (tenant_id, hold_id, item_id, unit_id),
 UNIQUE (tenant_id, hold_id, item_id, resource_kind, parent_id),
 FOREIGN KEY (tenant_id, hold_id, item_id) REFERENCES hold_item(tenant_id, hold_id, item_id),
 FOREIGN KEY (tenant_id, resource_kind, parent_id, unit_id)
   REFERENCES resource_capacity_unit(tenant_id, resource_kind, resource_id, id),
 EXCLUDE USING gist (tenant_id WITH =, unit_id WITH =, span WITH &&) WHERE (active)
);
CREATE INDEX resource_allocation_unit_active ON resource_allocation(tenant_id, unit_id) WHERE active;

CREATE TABLE stock_balance (
 tenant_id uuid NOT NULL,
 consumable_id uuid NOT NULL,
 reserved bigint NOT NULL DEFAULT 0 CHECK (reserved >= 0),
 consumed bigint NOT NULL DEFAULT 0 CHECK (consumed >= 0),
 version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
 PRIMARY KEY (tenant_id, consumable_id),
 FOREIGN KEY (tenant_id, consumable_id) REFERENCES consumable_resource(tenant_id, id)
);

CREATE TABLE quota_balance (
 tenant_id uuid NOT NULL,
 bucket_id uuid NOT NULL,
 general_held bigint NOT NULL DEFAULT 0 CHECK (general_held >= 0),
 general_used bigint NOT NULL DEFAULT 0 CHECK (general_used >= 0),
 version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
 PRIMARY KEY (tenant_id, bucket_id),
 FOREIGN KEY (tenant_id, bucket_id) REFERENCES resource_quota_bucket(tenant_id, id)
);

CREATE TABLE stock_reservation (
 tenant_id uuid NOT NULL,
 hold_id uuid NOT NULL,
 item_id uuid NOT NULL,
 consumable_id uuid NOT NULL,
 quantity bigint NOT NULL CHECK (quantity > 0),
 released_at timestamptz CHECK (released_at IS NULL OR isfinite(released_at)),
 PRIMARY KEY (tenant_id, hold_id, item_id, consumable_id),
 FOREIGN KEY (tenant_id, hold_id, item_id) REFERENCES hold_item(tenant_id, hold_id, item_id),
 FOREIGN KEY (tenant_id, consumable_id) REFERENCES stock_balance(tenant_id, consumable_id)
);
CREATE INDEX stock_reservation_active ON stock_reservation(tenant_id, consumable_id) WHERE released_at IS NULL;

CREATE TABLE quota_reservation (
 tenant_id uuid NOT NULL,
 hold_id uuid NOT NULL,
 item_id uuid NOT NULL,
 bucket_id uuid NOT NULL,
 quantity bigint NOT NULL CHECK (quantity > 0),
 released_at timestamptz CHECK (released_at IS NULL OR isfinite(released_at)),
 PRIMARY KEY (tenant_id, hold_id, item_id, bucket_id),
 FOREIGN KEY (tenant_id, hold_id, item_id) REFERENCES hold_item(tenant_id, hold_id, item_id),
 FOREIGN KEY (tenant_id, bucket_id) REFERENCES quota_balance(tenant_id, bucket_id)
);
CREATE INDEX quota_reservation_active ON quota_reservation(tenant_id, bucket_id) WHERE released_at IS NULL;

CREATE TABLE operation_receipt (
 tenant_id uuid NOT NULL,
 principal_id uuid NOT NULL,
 operation_type varchar(32) NOT NULL CHECK (operation_type IN ('CREATE_HOLD')),
 idempotency_key uuid NOT NULL,
 request_digest varchar(64) NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
 hold_id uuid NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
 result_payload jsonb NOT NULL CHECK (jsonb_typeof(result_payload) = 'object'),
 PRIMARY KEY (tenant_id, principal_id, operation_type, idempotency_key),
 FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
 FOREIGN KEY (tenant_id, hold_id) REFERENCES booking_hold(tenant_id, id)
);

CREATE TABLE occupancy_day_version (
 tenant_id uuid NOT NULL,
 subject_kind varchar(16) NOT NULL CHECK (subject_kind IN ('UNIT', 'PATIENT')),
 subject_id uuid NOT NULL,
 utc_day date NOT NULL,
 version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
 PRIMARY KEY (tenant_id, subject_kind, subject_id, utc_day),
 FOREIGN KEY (tenant_id) REFERENCES tenant(id)
);

-- Verified no prior stock/quota ledger or deduction writer exists between V39 and V40;
-- backfill zero balances (version=1) for all existing V39 definitions.
INSERT INTO stock_balance(tenant_id, consumable_id, reserved, consumed, version)
SELECT tenant_id, id, 0, 0, 1 FROM consumable_resource;

INSERT INTO quota_balance(tenant_id, bucket_id, general_held, general_used, version)
SELECT tenant_id, id, 0, 0, 1 FROM resource_quota_bucket;

-- Ensure every newly created consumable or quota bucket gets its balance row in the same transaction.
-- Qualified with TG_TABLE_SCHEMA to remain search_path-safe during upgrades and multi-schema tests.
CREATE FUNCTION initialize_stock_balance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 EXECUTE format('INSERT INTO %I.stock_balance(tenant_id,consumable_id,reserved,consumed,version) VALUES($1,$2,0,0,1)', TG_TABLE_SCHEMA)
 USING NEW.tenant_id, NEW.id;
 RETURN NEW;
END $$;
CREATE TRIGGER consumable_stock_balance AFTER INSERT ON consumable_resource
 FOR EACH ROW EXECUTE FUNCTION initialize_stock_balance();

CREATE FUNCTION initialize_quota_balance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 EXECUTE format('INSERT INTO %I.quota_balance(tenant_id,bucket_id,general_held,general_used,version) VALUES($1,$2,0,0,1)', TG_TABLE_SCHEMA)
 USING NEW.tenant_id, NEW.id;
 RETURN NEW;
END $$;
CREATE TRIGGER quota_bucket_balance AFTER INSERT ON resource_quota_bucket
 FOR EACH ROW EXECUTE FUNCTION initialize_quota_balance();
