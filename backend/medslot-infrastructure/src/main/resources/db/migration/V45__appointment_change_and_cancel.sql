-- D-M04-02 r1 (ADR-002 cancel & atomic reschedule limited decision ACCEPTED 2026-12-15):
-- Forward incremental migration on top of V44.
-- 1. Adds booking_hold.commitment_ended_at for full-cancel order rebooking without mutating CONFIRMED history.
-- 2. Extends appointment & exam_task states with CANCELLED and partial unique active-order index.
-- 3. Extends operation_receipt with CANCEL and RESCHEDULE.
-- 4. Adds immutable appointment_change table (preview intention + applied history).

ALTER TABLE booking_hold
 ADD COLUMN commitment_ended_at timestamptz CHECK (commitment_ended_at IS NULL OR isfinite(commitment_ended_at)),
 ADD CONSTRAINT booking_hold_commitment_ended_v45 CHECK (commitment_ended_at IS NULL OR state = 'CONFIRMED');

DROP INDEX booking_hold_active_order;
CREATE UNIQUE INDEX booking_hold_active_order
 ON booking_hold(tenant_id, order_id)
 WHERE state = 'HELD' OR (state = 'CONFIRMED' AND commitment_ended_at IS NULL);

-- Relax appointment status CHECK and replace UNIQUE(tenant_id, order_id) with non-CANCELLED partial unique index.
DO $$
DECLARE c record;
BEGIN
 FOR c IN
   SELECT conname FROM pg_constraint
   WHERE conrelid = (current_schema() || '.appointment')::regclass
     AND contype = 'c'
     AND pg_get_constraintdef(oid) LIKE '%CONFIRMED%'
     AND pg_get_constraintdef(oid) LIKE '%COMPLETED%'
 LOOP
   EXECUTE format('ALTER TABLE appointment DROP CONSTRAINT %I', c.conname);
 END LOOP;
 FOR c IN
   SELECT conname FROM pg_constraint
   WHERE conrelid = (current_schema() || '.appointment')::regclass
     AND contype = 'u'
     AND pg_get_constraintdef(oid) = 'UNIQUE (tenant_id, order_id)'
 LOOP
   EXECUTE format('ALTER TABLE appointment DROP CONSTRAINT %I', c.conname);
 END LOOP;
END $$;

ALTER TABLE appointment
 ADD COLUMN cancelled_at timestamptz CHECK (cancelled_at IS NULL OR isfinite(cancelled_at)),
 ADD CONSTRAINT appointment_status_v45 CHECK (status IN ('CONFIRMED', 'CHECKED_IN', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED')),
 ADD CONSTRAINT appointment_cancelled_v45 CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL)),
 ADD CONSTRAINT appointment_end_exclusive_v45 CHECK (NOT (completed_at IS NOT NULL AND cancelled_at IS NOT NULL));

CREATE UNIQUE INDEX appointment_active_order_uq
 ON appointment(tenant_id, order_id)
 WHERE status <> 'CANCELLED';

-- Extend exam_task with CANCELLED state (allows preserved checked_in_at from WAITING, forbids started/ended).
DO $$
DECLARE c record;
BEGIN
 FOR c IN
   SELECT conname FROM pg_constraint
   WHERE conrelid = (current_schema() || '.exam_task')::regclass
     AND contype = 'c'
     AND pg_get_constraintdef(oid) LIKE '%SCHEDULED%'
 LOOP
   EXECUTE format('ALTER TABLE exam_task DROP CONSTRAINT %I', c.conname);
 END LOOP;
END $$;

ALTER TABLE exam_task
 ADD COLUMN cancelled_at timestamptz CHECK (cancelled_at IS NULL OR isfinite(cancelled_at)),
 ADD CONSTRAINT exam_task_status_v45 CHECK (status IN ('SCHEDULED', 'WAITING', 'IN_SERVICE', 'COMPLETED', 'CANCELLED')),
 ADD CONSTRAINT exam_task_state_invariants_v45 CHECK (
   (status = 'SCHEDULED' AND checked_in_at IS NULL AND started_at IS NULL AND ended_at IS NULL AND patient_protected_until IS NULL AND cancelled_at IS NULL)
   OR (status = 'WAITING' AND checked_in_at IS NOT NULL AND started_at IS NULL AND ended_at IS NULL AND patient_protected_until IS NULL AND cancelled_at IS NULL)
   OR (status = 'IN_SERVICE' AND checked_in_at IS NOT NULL AND started_at IS NOT NULL AND started_by IS NOT NULL
       AND ended_at IS NULL AND patient_protected_until IS NULL AND started_at >= checked_in_at AND cancelled_at IS NULL)
   OR (status = 'COMPLETED' AND checked_in_at IS NOT NULL AND started_at IS NOT NULL AND started_by IS NOT NULL
       AND ended_at IS NOT NULL AND completed_by IS NOT NULL AND patient_protected_until IS NOT NULL
       AND started_at >= checked_in_at AND ended_at > started_at AND patient_protected_until >= ended_at AND cancelled_at IS NULL)
   OR (status = 'CANCELLED' AND cancelled_at IS NOT NULL AND started_at IS NULL AND ended_at IS NULL AND patient_protected_until IS NULL)
 );

-- Extend operation_receipt operation types with CANCEL and RESCHEDULE.
ALTER TABLE operation_receipt DROP CONSTRAINT operation_receipt_op_type_v41;
ALTER TABLE operation_receipt
 ADD CONSTRAINT operation_receipt_op_type_v45 CHECK (
   operation_type IN ('CREATE_HOLD', 'CONFIRM', 'CHECK_IN', 'START', 'COMPLETE', 'CANCEL', 'RESCHEDULE')
 );

-- Immutable appointment_change table: serves both 300s change preview intention and permanent applied change history.
CREATE TABLE appointment_change (
 tenant_id uuid NOT NULL,
 id uuid NOT NULL,
 principal_id uuid NOT NULL,
 patient_id uuid NOT NULL,
 appointment_id uuid NOT NULL,
 hold_id uuid NOT NULL,
 action varchar(16) NOT NULL CHECK (action IN ('CANCEL', 'RESCHEDULE')),
 group_id uuid NOT NULL,
 rank integer NOT NULL CHECK (rank >= 1 AND rank <= 5),
 expected_version bigint NOT NULL CHECK (expected_version > 0),
 format_version integer NOT NULL DEFAULT 1 CHECK (format_version = 1),
 old_snapshot jsonb NOT NULL CHECK (jsonb_typeof(old_snapshot) = 'object'),
 new_snapshot jsonb NOT NULL CHECK (jsonb_typeof(new_snapshot) = 'object'),
 constraints jsonb NOT NULL CHECK (jsonb_typeof(constraints) = 'object'),
 affected_task_ids jsonb NOT NULL CHECK (jsonb_typeof(affected_task_ids) = 'array'),
 reason varchar(256) NOT NULL CHECK (length(btrim(reason)) > 0),
 plan_digest varchar(64) NOT NULL CHECK (plan_digest ~ '^[0-9a-f]{64}$'),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
 expires_at timestamptz NOT NULL CHECK (isfinite(expires_at) AND expires_at > created_at),
 state varchar(16) NOT NULL DEFAULT 'VERIFIED' CHECK (state IN ('VERIFIED', 'APPLIED')),
 applied_at timestamptz CHECK (applied_at IS NULL OR isfinite(applied_at)),
 result_version bigint CHECK (result_version IS NULL OR result_version > expected_version),
 CHECK ((state = 'APPLIED') = (applied_at IS NOT NULL AND result_version IS NOT NULL)),
 PRIMARY KEY (tenant_id, id),
 UNIQUE (tenant_id, group_id, rank),
 FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
 FOREIGN KEY (tenant_id, appointment_id, hold_id, patient_id)
   REFERENCES appointment(tenant_id, id, hold_id, patient_id)
);

CREATE UNIQUE INDEX appointment_change_applied_ver_uq
 ON appointment_change(tenant_id, appointment_id, expected_version)
 WHERE state = 'APPLIED';

CREATE INDEX appointment_change_history_idx
 ON appointment_change(tenant_id, appointment_id, result_version DESC, id DESC)
 WHERE state = 'APPLIED';

CREATE FUNCTION protect_appointment_change_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP = 'DELETE' THEN
   RAISE EXCEPTION 'appointment_change rows cannot be deleted' USING ERRCODE = '23514';
 END IF;
 IF OLD.state <> 'VERIFIED' OR NEW.state <> 'APPLIED' THEN
   RAISE EXCEPTION 'appointment_change only allows VERIFIED -> APPLIED once' USING ERRCODE = '23514';
 END IF;
 IF NEW.principal_id IS DISTINCT FROM OLD.principal_id
    OR NEW.patient_id IS DISTINCT FROM OLD.patient_id
    OR NEW.appointment_id IS DISTINCT FROM OLD.appointment_id
    OR NEW.hold_id IS DISTINCT FROM OLD.hold_id
    OR NEW.action IS DISTINCT FROM OLD.action
    OR NEW.group_id IS DISTINCT FROM OLD.group_id
    OR NEW.rank IS DISTINCT FROM OLD.rank
    OR NEW.expected_version IS DISTINCT FROM OLD.expected_version
    OR NEW.format_version IS DISTINCT FROM OLD.format_version
    OR NEW.old_snapshot IS DISTINCT FROM OLD.old_snapshot
    OR NEW.new_snapshot IS DISTINCT FROM OLD.new_snapshot
    OR NEW.constraints IS DISTINCT FROM OLD.constraints
    OR NEW.affected_task_ids IS DISTINCT FROM OLD.affected_task_ids
    OR NEW.reason IS DISTINCT FROM OLD.reason
    OR NEW.plan_digest IS DISTINCT FROM OLD.plan_digest
    OR NEW.created_at IS DISTINCT FROM OLD.created_at
    OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
   RAISE EXCEPTION 'appointment_change immutable content cannot be modified' USING ERRCODE = '23514';
 END IF;
 RETURN NEW;
END $$;

CREATE TRIGGER trg_appointment_change_immutable
 BEFORE UPDATE OR DELETE ON appointment_change
 FOR EACH ROW EXECUTE FUNCTION protect_appointment_change_immutable();
