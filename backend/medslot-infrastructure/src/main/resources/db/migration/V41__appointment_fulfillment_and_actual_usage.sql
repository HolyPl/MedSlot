-- D-M03-01 r4 Phase III (ADR-002 r4 limited decision ACCEPTED 2026-12-14):
-- Forward incremental migration on top of V40.
-- Adds Confirm state on booking_hold, appointment, exam_task (with patient actual GiST),
-- actual_usage (with unit actual GiST and closed-fact immutability trigger),
-- reservation consumed_at transition, operation_receipt operation types, and usage_subject_version.

DO $$
DECLARE c record;
BEGIN
 FOR c IN
   SELECT conname FROM pg_constraint
   WHERE conrelid = (current_schema() || '.booking_hold')::regclass
     AND contype = 'c'
     AND (pg_get_constraintdef(oid) LIKE '%HELD%' OR pg_get_constraintdef(oid) LIKE '%released_at%')
 LOOP
   EXECUTE format('ALTER TABLE booking_hold DROP CONSTRAINT %I', c.conname);
 END LOOP;
END $$;

ALTER TABLE booking_hold
 ADD COLUMN confirmed_at timestamptz CHECK (confirmed_at IS NULL OR isfinite(confirmed_at)),
 ADD CONSTRAINT booking_hold_state_v41 CHECK (state IN ('HELD', 'CONFIRMED', 'EXPIRED')),
 ADD CONSTRAINT booking_hold_released_v41 CHECK ((state = 'EXPIRED') = (released_at IS NOT NULL)),
 ADD CONSTRAINT booking_hold_confirmed_v41 CHECK ((state = 'CONFIRMED') = (confirmed_at IS NOT NULL)),
 ADD CONSTRAINT booking_hold_confirmed_window_v41 CHECK (confirmed_at IS NULL OR (created_at <= confirmed_at AND confirmed_at < expires_at));

DROP INDEX booking_hold_active_order;
CREATE UNIQUE INDEX booking_hold_active_order ON booking_hold(tenant_id, order_id) WHERE state IN ('HELD', 'CONFIRMED');

CREATE TABLE appointment (
 tenant_id uuid NOT NULL,
 id uuid NOT NULL,
 hold_id uuid NOT NULL,
 patient_id uuid NOT NULL,
 order_id uuid NOT NULL,
 order_revision bigint NOT NULL CHECK (order_revision > 0),
 status varchar(24) NOT NULL CHECK (status IN ('CONFIRMED', 'CHECKED_IN', 'IN_PROGRESS', 'COMPLETED')),
 version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
 confirmed_at timestamptz NOT NULL CHECK (isfinite(confirmed_at)),
 completed_at timestamptz CHECK (completed_at IS NULL OR (isfinite(completed_at) AND completed_at >= confirmed_at)),
 CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL)),
 PRIMARY KEY (tenant_id, id),
 UNIQUE (tenant_id, hold_id),
 UNIQUE (tenant_id, order_id),
 UNIQUE (tenant_id, id, hold_id, patient_id),
 FOREIGN KEY (tenant_id, hold_id, patient_id, order_id, order_revision)
   REFERENCES booking_hold(tenant_id, id, patient_id, order_id, order_revision)
);
CREATE INDEX appointment_patient_lookup ON appointment(tenant_id, patient_id, id);

CREATE TABLE exam_task (
 tenant_id uuid NOT NULL,
 id uuid NOT NULL,
 appointment_id uuid NOT NULL,
 hold_id uuid NOT NULL,
 item_id uuid NOT NULL,
 patient_id uuid NOT NULL,
 department_id uuid NOT NULL,
 status varchar(24) NOT NULL CHECK (status IN ('SCHEDULED', 'WAITING', 'IN_SERVICE', 'COMPLETED')),
 version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
 checked_in_at timestamptz CHECK (checked_in_at IS NULL OR isfinite(checked_in_at)),
 started_at timestamptz CHECK (started_at IS NULL OR isfinite(started_at)),
 ended_at timestamptz CHECK (ended_at IS NULL OR isfinite(ended_at)),
 patient_protected_until timestamptz CHECK (patient_protected_until IS NULL OR isfinite(patient_protected_until)),
 started_by uuid,
 completed_by uuid,
 recovery_status varchar(24) NOT NULL DEFAULT 'NONE' CHECK (recovery_status IN ('NONE', 'AT_RISK')),
 recovery_reason text,
 recovery_source_task_id uuid,
 recovery_detected_at timestamptz CHECK (recovery_detected_at IS NULL OR isfinite(recovery_detected_at)),
 patient_actual_span tstzrange GENERATED ALWAYS AS (
   CASE WHEN started_at IS NOT NULL THEN tstzrange(started_at, patient_protected_until, '[)') END
 ) STORED,
 CHECK (
   (status = 'SCHEDULED' AND checked_in_at IS NULL AND started_at IS NULL AND ended_at IS NULL AND patient_protected_until IS NULL)
   OR (status = 'WAITING' AND checked_in_at IS NOT NULL AND started_at IS NULL AND ended_at IS NULL AND patient_protected_until IS NULL)
   OR (status = 'IN_SERVICE' AND checked_in_at IS NOT NULL AND started_at IS NOT NULL AND started_by IS NOT NULL
       AND ended_at IS NULL AND patient_protected_until IS NULL AND started_at >= checked_in_at)
   OR (status = 'COMPLETED' AND checked_in_at IS NOT NULL AND started_at IS NOT NULL AND started_by IS NOT NULL
       AND ended_at IS NOT NULL AND completed_by IS NOT NULL AND patient_protected_until IS NOT NULL
       AND started_at >= checked_in_at AND ended_at > started_at AND patient_protected_until >= ended_at)
 ),
 PRIMARY KEY (tenant_id, id),
 UNIQUE (tenant_id, hold_id, item_id),
 UNIQUE (tenant_id, id, hold_id, item_id),
 FOREIGN KEY (tenant_id, appointment_id, hold_id, patient_id)
   REFERENCES appointment(tenant_id, id, hold_id, patient_id),
 FOREIGN KEY (tenant_id, hold_id, item_id)
   REFERENCES hold_item(tenant_id, hold_id, item_id),
 FOREIGN KEY (tenant_id, department_id) REFERENCES department(tenant_id, id),
 FOREIGN KEY (tenant_id, started_by) REFERENCES principal(tenant_id, id),
 FOREIGN KEY (tenant_id, completed_by) REFERENCES principal(tenant_id, id),
 EXCLUDE USING gist (tenant_id WITH =, patient_id WITH =, patient_actual_span WITH &&) WHERE (patient_actual_span IS NOT NULL)
);
CREATE UNIQUE INDEX exam_task_patient_open_usage ON exam_task(tenant_id, patient_id) WHERE started_at IS NOT NULL AND ended_at IS NULL;
CREATE INDEX exam_task_by_appointment ON exam_task(tenant_id, appointment_id, id);
CREATE INDEX exam_task_pending_scan ON exam_task(tenant_id, status, id) WHERE status IN ('SCHEDULED', 'WAITING');

CREATE TABLE actual_usage (
 tenant_id uuid NOT NULL,
 task_id uuid NOT NULL,
 hold_id uuid NOT NULL,
 item_id uuid NOT NULL,
 unit_id uuid NOT NULL,
 started_at timestamptz NOT NULL CHECK (isfinite(started_at)),
 ended_at timestamptz CHECK (ended_at IS NULL OR isfinite(ended_at)),
 protected_until timestamptz CHECK (protected_until IS NULL OR isfinite(protected_until)),
 usage_span tstzrange GENERATED ALWAYS AS (tstzrange(started_at, protected_until, '[)')) STORED,
 CHECK (
   (ended_at IS NULL AND protected_until IS NULL)
   OR (ended_at IS NOT NULL AND protected_until IS NOT NULL AND started_at < ended_at AND ended_at <= protected_until)
 ),
 PRIMARY KEY (tenant_id, task_id, unit_id),
 FOREIGN KEY (tenant_id, task_id, hold_id, item_id) REFERENCES exam_task(tenant_id, id, hold_id, item_id),
 FOREIGN KEY (tenant_id, hold_id, item_id, unit_id) REFERENCES resource_allocation(tenant_id, hold_id, item_id, unit_id),
 EXCLUDE USING gist (tenant_id WITH =, unit_id WITH =, usage_span WITH &&)
);
CREATE UNIQUE INDEX actual_usage_unit_open ON actual_usage(tenant_id, unit_id) WHERE ended_at IS NULL;

CREATE FUNCTION protect_actual_usage_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP = 'DELETE' THEN
   RAISE EXCEPTION 'actual usage medical fact cannot be deleted' USING ERRCODE = '23514';
 END IF;
 IF OLD.ended_at IS NOT NULL THEN
   RAISE EXCEPTION 'closed actual usage cannot be modified' USING ERRCODE = '23514';
 END IF;
 IF NEW.started_at IS DISTINCT FROM OLD.started_at OR NEW.ended_at IS NULL OR NEW.protected_until IS NULL THEN
   RAISE EXCEPTION 'actual usage only allows open -> closed transition' USING ERRCODE = '23514';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER immutable_closed_actual_usage BEFORE UPDATE OR DELETE ON actual_usage
 FOR EACH ROW EXECUTE FUNCTION protect_actual_usage_history();

ALTER TABLE stock_reservation
 ADD COLUMN consumed_at timestamptz CHECK (consumed_at IS NULL OR isfinite(consumed_at)),
 ADD CONSTRAINT stock_reservation_exclusive_end CHECK (NOT (released_at IS NOT NULL AND consumed_at IS NOT NULL));
DROP INDEX stock_reservation_active;
CREATE INDEX stock_reservation_active ON stock_reservation(tenant_id, consumable_id)
 WHERE released_at IS NULL AND consumed_at IS NULL;

ALTER TABLE quota_reservation
 ADD COLUMN consumed_at timestamptz CHECK (consumed_at IS NULL OR isfinite(consumed_at)),
 ADD CONSTRAINT quota_reservation_exclusive_end CHECK (NOT (released_at IS NOT NULL AND consumed_at IS NOT NULL));
DROP INDEX quota_reservation_active;
CREATE INDEX quota_reservation_active ON quota_reservation(tenant_id, bucket_id)
 WHERE released_at IS NULL AND consumed_at IS NULL;

DO $$
DECLARE c record;
BEGIN
 FOR c IN
   SELECT conname FROM pg_constraint
   WHERE conrelid = (current_schema() || '.operation_receipt')::regclass
     AND contype = 'c'
     AND pg_get_constraintdef(oid) LIKE '%CREATE_HOLD%'
 LOOP
   EXECUTE format('ALTER TABLE operation_receipt DROP CONSTRAINT %I', c.conname);
 END LOOP;
END $$;
ALTER TABLE operation_receipt
 ADD CONSTRAINT operation_receipt_op_type_v41 CHECK (operation_type IN ('CREATE_HOLD', 'CONFIRM', 'CHECK_IN', 'START', 'COMPLETE'));

CREATE TABLE usage_subject_version (
 tenant_id uuid NOT NULL,
 subject_kind varchar(16) NOT NULL CHECK (subject_kind IN ('UNIT', 'PATIENT')),
 subject_id uuid NOT NULL,
 version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
 PRIMARY KEY (tenant_id, subject_kind, subject_id),
 FOREIGN KEY (tenant_id) REFERENCES tenant(id)
);
