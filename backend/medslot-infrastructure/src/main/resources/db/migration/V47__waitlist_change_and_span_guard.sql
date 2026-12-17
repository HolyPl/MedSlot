-- D-M05-02 r2 (ADR-005 waitlist limited decision r1 ACCEPTED 2026-12-15):
-- Forward incremental migration on top of V46.
-- 1. Extends appointment_change with purpose ('BOOKING' | 'WAITLIST'), waitlist bindings, and REVOKED state.
-- 2. Extends waitlist_entry with CHANGE improvement mode, target task versions, fixed task snapshot, baseline metrics,
--    and tenant+patient composite FK to appointment.
-- 3. Extends waitlist_offer to support CHANGE mode (nullable plan_id/hold_id, exclusive change_id FK, offer_digest, delta_snapshot).
-- 4. Adds waitlist_chain_appointment unique table (at most 1 successful reschedule per appointment per chain).
-- 5. Extends waitlist_work with prefix_checkpoint and release_batches (multi-watermark continuation).
-- 6. Adds PostgreSQL shared exclusion table booking_span_guard (GiST across ordinary hold_item, resource_allocation,
--    and waitlist CHANGE delta spans), backfills all active ordinary rows under migration lock with bidirectional EXCEPT
--    verification, and installs source-table mirror triggers + direct-mutation protection trigger.
-- 7. Adds waitlist_delta_stock_reservation and waitlist_delta_quota_reservation with real FKs to stock_balance/quota_balance.

-- 1. Extend appointment_change with purpose isolation ('BOOKING' | 'WAITLIST') and REVOKED terminal state.
DO $$
DECLARE c record;
BEGIN
  FOR c IN
    SELECT conname FROM pg_constraint
    WHERE conrelid = (current_schema() || '.appointment_change')::regclass
      AND contype = 'c'
      AND (pg_get_constraintdef(oid) LIKE '%VERIFIED%' OR pg_get_constraintdef(oid) LIKE '%APPLIED%')
  LOOP
    EXECUTE format('ALTER TABLE appointment_change DROP CONSTRAINT %I', c.conname);
  END LOOP;
END $$;

ALTER TABLE appointment_change
  ADD COLUMN purpose varchar(16) NOT NULL DEFAULT 'BOOKING' CHECK (purpose IN ('BOOKING', 'WAITLIST')),
  ADD COLUMN waitlist_entry_id uuid,
  ADD COLUMN waitlist_offer_id uuid,
  ADD COLUMN revoked_at timestamptz CHECK (revoked_at IS NULL OR isfinite(revoked_at)),
  ADD CONSTRAINT appointment_change_state_v47 CHECK (state IN ('VERIFIED', 'APPLIED', 'REVOKED')),
  ADD CONSTRAINT appointment_change_applied_v47 CHECK ((state = 'APPLIED') = (applied_at IS NOT NULL AND result_version IS NOT NULL)),
  ADD CONSTRAINT appointment_change_revoked_v47 CHECK ((state = 'REVOKED') = (revoked_at IS NOT NULL)),
  ADD CONSTRAINT appointment_change_terminal_excl_v47 CHECK (NOT (applied_at IS NOT NULL AND revoked_at IS NOT NULL)),
  ADD CONSTRAINT appointment_change_purpose_v47 CHECK (
    (purpose = 'BOOKING' AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL)
    OR (purpose = 'WAITLIST' AND waitlist_entry_id IS NOT NULL AND waitlist_offer_id IS NOT NULL)
  );

CREATE OR REPLACE FUNCTION protect_appointment_change_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'appointment_change rows cannot be deleted' USING ERRCODE = '23514';
  END IF;
  IF OLD.state <> 'VERIFIED' OR NEW.state NOT IN ('APPLIED', 'REVOKED') THEN
    RAISE EXCEPTION 'appointment_change only allows VERIFIED -> APPLIED or REVOKED once' USING ERRCODE = '23514';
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
     OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
     OR NEW.purpose IS DISTINCT FROM OLD.purpose
     OR NEW.waitlist_entry_id IS DISTINCT FROM OLD.waitlist_entry_id
     OR NEW.waitlist_offer_id IS DISTINCT FROM OLD.waitlist_offer_id THEN
    RAISE EXCEPTION 'appointment_change immutable content cannot be modified' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END $$;

-- 2. Extend waitlist_entry with CHANGE improvement mode, frozen baseline, and composite FK to appointment.
ALTER TABLE appointment
  ADD CONSTRAINT appointment_tenant_id_patient_uq UNIQUE (tenant_id, id, patient_id);

ALTER TABLE waitlist_entry
  ADD COLUMN improvement_mode varchar(16) NOT NULL DEFAULT 'NONE' CHECK (improvement_mode IN ('NONE', 'EARLIER', 'BETTER')),
  ADD COLUMN target_task_versions jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(target_task_versions) = 'object'),
  ADD COLUMN fixed_task_snapshot jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(fixed_task_snapshot) = 'array'),
  ADD COLUMN baseline_metrics jsonb CHECK (baseline_metrics IS NULL OR jsonb_typeof(baseline_metrics) = 'object'),
  ADD CONSTRAINT waitlist_entry_mode_improvement_v47 CHECK (
    (mode = 'NEW' AND improvement_mode = 'NONE')
    OR (mode = 'CHANGE' AND improvement_mode IN ('EARLIER', 'BETTER'))
  ),
  ADD CONSTRAINT waitlist_entry_source_appt_fk_v47
    FOREIGN KEY (tenant_id, source_appointment_id, patient_id)
    REFERENCES appointment(tenant_id, id, patient_id);

CREATE INDEX waitlist_entry_source_appt_active
  ON waitlist_entry(tenant_id, source_appointment_id)
  WHERE state IN ('WAITING', 'INVITED') AND source_appointment_id IS NOT NULL;

-- 3. Extend waitlist_offer for CHANGE mode (mutually exclusive NEW plan_id+hold_id vs CHANGE change_id).
ALTER TABLE waitlist_offer
  ALTER COLUMN plan_id DROP NOT NULL,
  ADD COLUMN offer_mode varchar(16) NOT NULL DEFAULT 'NEW' CHECK (offer_mode IN ('NEW', 'CHANGE')),
  ADD COLUMN change_id uuid,
  ADD COLUMN offer_digest varchar(64) CHECK (offer_digest IS NULL OR offer_digest ~ '^[0-9a-f]{64}$'),
  ADD COLUMN delta_snapshot jsonb CHECK (delta_snapshot IS NULL OR jsonb_typeof(delta_snapshot) = 'object'),
  ADD CONSTRAINT waitlist_offer_mode_source_v47 CHECK (
    (offer_mode = 'NEW' AND plan_id IS NOT NULL AND hold_id IS NOT NULL AND change_id IS NULL)
    OR (offer_mode = 'CHANGE' AND plan_id IS NULL AND hold_id IS NULL AND change_id IS NOT NULL AND offer_digest IS NOT NULL AND delta_snapshot IS NOT NULL)
  ),
  ADD CONSTRAINT waitlist_offer_change_fk_v47
    FOREIGN KEY (tenant_id, change_id) REFERENCES appointment_change(tenant_id, id);

CREATE UNIQUE INDEX waitlist_offer_change_uq
  ON waitlist_offer(tenant_id, change_id)
  WHERE change_id IS NOT NULL;

CREATE INDEX waitlist_offer_pending_change_due
  ON waitlist_offer(expires_at, tenant_id, id)
  WHERE state = 'PENDING' AND offer_mode = 'CHANGE';

-- 4. Persistent per-chain appointment reschedule uniqueness (prevents cycles & >1 adjustment per appointment per chain).
CREATE TABLE waitlist_chain_appointment (
  tenant_id uuid NOT NULL,
  chain_id uuid NOT NULL,
  appointment_id uuid NOT NULL,
  offer_id uuid NOT NULL,
  applied_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(applied_at)),
  PRIMARY KEY (tenant_id, chain_id, appointment_id),
  FOREIGN KEY (tenant_id, chain_id) REFERENCES waitlist_chain(tenant_id, chain_id),
  FOREIGN KEY (tenant_id, appointment_id) REFERENCES appointment(tenant_id, id),
  FOREIGN KEY (tenant_id, offer_id) REFERENCES waitlist_offer(tenant_id, id)
);

-- 5. Extend waitlist_work with prefix_checkpoint and watermarked release_batches.
ALTER TABLE waitlist_work
  ADD COLUMN prefix_checkpoint jsonb CHECK (prefix_checkpoint IS NULL OR jsonb_typeof(prefix_checkpoint) = 'object'),
  ADD COLUMN release_batches jsonb CHECK (release_batches IS NULL OR jsonb_typeof(release_batches) = 'array');

-- 6. Shared PostgreSQL GiST exclusion table booking_span_guard across ordinary hold_item, resource_allocation, and waitlist CHANGE delta spans.
CREATE TABLE booking_span_guard (
  tenant_id uuid NOT NULL,
  id uuid NOT NULL DEFAULT gen_random_uuid(),
  source_kind varchar(24) NOT NULL CHECK (source_kind IN ('HOLD_ITEM', 'RESOURCE_ALLOCATION', 'WAITLIST_DELTA')),
  subject_kind varchar(16) NOT NULL CHECK (subject_kind IN ('PATIENT', 'UNIT')),
  subject_id uuid NOT NULL,
  span tstzrange NOT NULL CHECK (
    NOT isempty(span)
    AND lower_inc(span) AND NOT upper_inc(span)
    AND NOT lower_inf(span) AND NOT upper_inf(span)
    AND isfinite(lower(span)) AND isfinite(upper(span))
  ),
  hold_id uuid,
  item_id uuid,
  unit_id uuid,
  offer_id uuid,
  fragment_seq integer CHECK (fragment_seq IS NULL OR fragment_seq >= 0),
  CHECK (
    (source_kind = 'HOLD_ITEM' AND subject_kind = 'PATIENT' AND hold_id IS NOT NULL AND item_id IS NOT NULL AND unit_id IS NULL AND offer_id IS NULL AND fragment_seq IS NULL)
    OR (source_kind = 'RESOURCE_ALLOCATION' AND subject_kind = 'UNIT' AND hold_id IS NOT NULL AND item_id IS NOT NULL AND unit_id IS NOT NULL AND subject_id = unit_id AND offer_id IS NULL AND fragment_seq IS NULL)
    OR (source_kind = 'WAITLIST_DELTA' AND hold_id IS NULL AND item_id IS NULL AND unit_id IS NULL AND offer_id IS NOT NULL AND fragment_seq IS NOT NULL)
  ),
  PRIMARY KEY (tenant_id, id),
  FOREIGN KEY (tenant_id, hold_id, item_id) REFERENCES hold_item(tenant_id, hold_id, item_id),
  FOREIGN KEY (tenant_id, hold_id, item_id, unit_id) REFERENCES resource_allocation(tenant_id, hold_id, item_id, unit_id),
  FOREIGN KEY (tenant_id, offer_id) REFERENCES waitlist_offer(tenant_id, id),
  EXCLUDE USING gist (tenant_id WITH =, subject_kind WITH =, subject_id WITH =, span WITH &&)
);

CREATE UNIQUE INDEX booking_span_guard_hold_item_uq
  ON booking_span_guard(tenant_id, hold_id, item_id)
  WHERE source_kind = 'HOLD_ITEM';

CREATE UNIQUE INDEX booking_span_guard_res_alloc_uq
  ON booking_span_guard(tenant_id, hold_id, item_id, unit_id)
  WHERE source_kind = 'RESOURCE_ALLOCATION';

CREATE UNIQUE INDEX booking_span_guard_delta_uq
  ON booking_span_guard(tenant_id, offer_id, subject_kind, subject_id, fragment_seq)
  WHERE source_kind = 'WAITLIST_DELTA';

CREATE INDEX booking_span_guard_delta_lookup
  ON booking_span_guard(tenant_id, subject_kind, subject_id)
  WHERE source_kind = 'WAITLIST_DELTA';

CREATE INDEX booking_span_guard_offer_lookup
  ON booking_span_guard(tenant_id, offer_id)
  WHERE source_kind = 'WAITLIST_DELTA';

-- Protect ordinary mirror rows in booking_span_guard against direct non-trigger mutation/forgery.
CREATE OR REPLACE FUNCTION protect_booking_span_guard_ordinary() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  sync_on text := current_setting('medslot.guard_mirror_sync', true);
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.source_kind IN ('HOLD_ITEM', 'RESOURCE_ALLOCATION') AND sync_on IS DISTINCT FROM 'on' THEN
      RAISE EXCEPTION 'ordinary booking_span_guard rows may only be maintained by source-table triggers'
        USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
  ELSIF TG_OP = 'UPDATE' THEN
    IF (OLD.source_kind IN ('HOLD_ITEM', 'RESOURCE_ALLOCATION') OR NEW.source_kind IN ('HOLD_ITEM', 'RESOURCE_ALLOCATION'))
       AND sync_on IS DISTINCT FROM 'on' THEN
      RAISE EXCEPTION 'ordinary booking_span_guard rows may only be maintained by source-table triggers'
        USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
  ELSE
    IF OLD.source_kind IN ('HOLD_ITEM', 'RESOURCE_ALLOCATION') AND sync_on IS DISTINCT FROM 'on' THEN
      RAISE EXCEPTION 'ordinary booking_span_guard rows may only be deleted by source-table triggers'
        USING ERRCODE = '23514';
    END IF;
    RETURN OLD;
  END IF;
END $$;

CREATE TRIGGER trg_booking_span_guard_protect
  BEFORE INSERT OR UPDATE OR DELETE ON booking_span_guard
  FOR EACH ROW EXECUTE FUNCTION protect_booking_span_guard_ordinary();

-- Mirror triggers on hold_item (PATIENT spans).
CREATE OR REPLACE FUNCTION sync_hold_item_to_span_guard_after() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  PERFORM set_config('medslot.guard_mirror_sync', 'on', true);
  IF TG_OP = 'UPDATE' AND OLD.active THEN
    DELETE FROM booking_span_guard
    WHERE tenant_id = OLD.tenant_id AND source_kind = 'HOLD_ITEM'
      AND hold_id = OLD.hold_id AND item_id = OLD.item_id;
  END IF;
  IF NEW.active THEN
    INSERT INTO booking_span_guard(tenant_id, source_kind, subject_kind, subject_id, span, hold_id, item_id)
    VALUES (NEW.tenant_id, 'HOLD_ITEM', 'PATIENT', NEW.patient_id, NEW.patient_span, NEW.hold_id, NEW.item_id);
  END IF;
  PERFORM set_config('medslot.guard_mirror_sync', 'off', true);
  RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION sync_hold_item_to_span_guard_before_del() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.active THEN
    PERFORM set_config('medslot.guard_mirror_sync', 'on', true);
    DELETE FROM booking_span_guard
    WHERE tenant_id = OLD.tenant_id AND source_kind = 'HOLD_ITEM'
      AND hold_id = OLD.hold_id AND item_id = OLD.item_id;
    PERFORM set_config('medslot.guard_mirror_sync', 'off', true);
  END IF;
  RETURN OLD;
END $$;

CREATE TRIGGER trg_hold_item_span_guard_after
  AFTER INSERT OR UPDATE ON hold_item
  FOR EACH ROW EXECUTE FUNCTION sync_hold_item_to_span_guard_after();

CREATE TRIGGER trg_hold_item_span_guard_before_del
  BEFORE DELETE ON hold_item
  FOR EACH ROW EXECUTE FUNCTION sync_hold_item_to_span_guard_before_del();

-- Mirror triggers on resource_allocation (UNIT spans).
CREATE OR REPLACE FUNCTION sync_res_alloc_to_span_guard_after() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  PERFORM set_config('medslot.guard_mirror_sync', 'on', true);
  IF TG_OP = 'UPDATE' AND OLD.active THEN
    DELETE FROM booking_span_guard
    WHERE tenant_id = OLD.tenant_id AND source_kind = 'RESOURCE_ALLOCATION'
      AND hold_id = OLD.hold_id AND item_id = OLD.item_id AND unit_id = OLD.unit_id;
  END IF;
  IF NEW.active THEN
    INSERT INTO booking_span_guard(tenant_id, source_kind, subject_kind, subject_id, span, hold_id, item_id, unit_id)
    VALUES (NEW.tenant_id, 'RESOURCE_ALLOCATION', 'UNIT', NEW.unit_id, NEW.span, NEW.hold_id, NEW.item_id, NEW.unit_id);
  END IF;
  PERFORM set_config('medslot.guard_mirror_sync', 'off', true);
  RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION sync_res_alloc_to_span_guard_before_del() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.active THEN
    PERFORM set_config('medslot.guard_mirror_sync', 'on', true);
    DELETE FROM booking_span_guard
    WHERE tenant_id = OLD.tenant_id AND source_kind = 'RESOURCE_ALLOCATION'
      AND hold_id = OLD.hold_id AND item_id = OLD.item_id AND unit_id = OLD.unit_id;
    PERFORM set_config('medslot.guard_mirror_sync', 'off', true);
  END IF;
  RETURN OLD;
END $$;

CREATE TRIGGER trg_res_alloc_span_guard_after
  AFTER INSERT OR UPDATE ON resource_allocation
  FOR EACH ROW EXECUTE FUNCTION sync_res_alloc_to_span_guard_after();

CREATE TRIGGER trg_res_alloc_span_guard_before_del
  BEFORE DELETE ON resource_allocation
  FOR EACH ROW EXECUTE FUNCTION sync_res_alloc_to_span_guard_before_del();

-- Locked migration backfill from all existing active hold_item & resource_allocation rows + bidirectional EXCEPT assertion.
DO $$
DECLARE
  diff_count bigint;
BEGIN
  LOCK TABLE hold_item, resource_allocation IN SHARE ROW EXCLUSIVE MODE;
  PERFORM set_config('medslot.guard_mirror_sync', 'on', true);

  INSERT INTO booking_span_guard(tenant_id, source_kind, subject_kind, subject_id, span, hold_id, item_id)
  SELECT tenant_id, 'HOLD_ITEM', 'PATIENT', patient_id, patient_span, hold_id, item_id
  FROM hold_item
  WHERE active;

  INSERT INTO booking_span_guard(tenant_id, source_kind, subject_kind, subject_id, span, hold_id, item_id, unit_id)
  SELECT tenant_id, 'RESOURCE_ALLOCATION', 'UNIT', unit_id, span, hold_id, item_id, unit_id
  FROM resource_allocation
  WHERE active;

  PERFORM set_config('medslot.guard_mirror_sync', 'off', true);

  -- Bidirectional EXCEPT check for HOLD_ITEM
  SELECT count(*) INTO diff_count FROM (
    (SELECT tenant_id, hold_id, item_id, patient_id AS subject_id, patient_span AS span FROM hold_item WHERE active
     EXCEPT
     SELECT tenant_id, hold_id, item_id, subject_id, span FROM booking_span_guard WHERE source_kind = 'HOLD_ITEM')
    UNION ALL
    (SELECT tenant_id, hold_id, item_id, subject_id, span FROM booking_span_guard WHERE source_kind = 'HOLD_ITEM'
     EXCEPT
     SELECT tenant_id, hold_id, item_id, patient_id AS subject_id, patient_span AS span FROM hold_item WHERE active)
  ) d;
  IF diff_count <> 0 THEN
    RAISE EXCEPTION 'V47 booking_span_guard HOLD_ITEM backfill mismatch: % rows', diff_count;
  END IF;

  -- Bidirectional EXCEPT check for RESOURCE_ALLOCATION
  SELECT count(*) INTO diff_count FROM (
    (SELECT tenant_id, hold_id, item_id, unit_id, span FROM resource_allocation WHERE active
     EXCEPT
     SELECT tenant_id, hold_id, item_id, unit_id, span FROM booking_span_guard WHERE source_kind = 'RESOURCE_ALLOCATION')
    UNION ALL
    (SELECT tenant_id, hold_id, item_id, unit_id, span FROM booking_span_guard WHERE source_kind = 'RESOURCE_ALLOCATION'
     EXCEPT
     SELECT tenant_id, hold_id, item_id, unit_id, span FROM resource_allocation WHERE active)
  ) d;
  IF diff_count <> 0 THEN
    RAISE EXCEPTION 'V47 booking_span_guard RESOURCE_ALLOCATION backfill mismatch: % rows', diff_count;
  END IF;
END $$;

-- 7. Positive delta quantity reservation tables with strict FKs to stock_balance & quota_balance (no polymorphic bucketId!).
CREATE TABLE waitlist_delta_stock_reservation (
  tenant_id uuid NOT NULL,
  offer_id uuid NOT NULL,
  consumable_id uuid NOT NULL,
  quantity bigint NOT NULL CHECK (quantity > 0),
  released_at timestamptz CHECK (released_at IS NULL OR isfinite(released_at)),
  converted_at timestamptz CHECK (converted_at IS NULL OR isfinite(converted_at)),
  CHECK (NOT (released_at IS NOT NULL AND converted_at IS NOT NULL)),
  PRIMARY KEY (tenant_id, offer_id, consumable_id),
  FOREIGN KEY (tenant_id, offer_id) REFERENCES waitlist_offer(tenant_id, id),
  FOREIGN KEY (tenant_id, consumable_id) REFERENCES stock_balance(tenant_id, consumable_id)
);

CREATE INDEX waitlist_delta_stock_active
  ON waitlist_delta_stock_reservation(tenant_id, consumable_id)
  WHERE released_at IS NULL AND converted_at IS NULL;

CREATE TABLE waitlist_delta_quota_reservation (
  tenant_id uuid NOT NULL,
  offer_id uuid NOT NULL,
  bucket_id uuid NOT NULL,
  quantity bigint NOT NULL CHECK (quantity > 0),
  released_at timestamptz CHECK (released_at IS NULL OR isfinite(released_at)),
  converted_at timestamptz CHECK (converted_at IS NULL OR isfinite(converted_at)),
  CHECK (NOT (released_at IS NOT NULL AND converted_at IS NOT NULL)),
  PRIMARY KEY (tenant_id, offer_id, bucket_id),
  FOREIGN KEY (tenant_id, offer_id) REFERENCES waitlist_offer(tenant_id, id),
  FOREIGN KEY (tenant_id, bucket_id) REFERENCES quota_balance(tenant_id, bucket_id)
);

CREATE INDEX waitlist_delta_quota_active
  ON waitlist_delta_quota_reservation(tenant_id, bucket_id)
  WHERE released_at IS NULL AND converted_at IS NULL;
