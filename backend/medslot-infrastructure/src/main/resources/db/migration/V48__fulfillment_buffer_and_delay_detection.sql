-- V48: Module 6 Onsite Fulfillment, Independent Fixed Buffer, Reviewed Attendance Policy & Durable Delay Detection (D-M06-01 r1)

-- 1. Independent non-negative fixed buffer on exam_occupation_offset (strictly separated from cleanup after_seconds)
ALTER TABLE exam_occupation_offset
    ADD COLUMN buffer_seconds integer NOT NULL DEFAULT 0 CHECK (buffer_seconds >= 0);

-- 2. Immutable original planned timestamps on exam_task (backfilled from booking_hold.canonical_plan when provable, NULL otherwise)
ALTER TABLE exam_task
    ADD COLUMN original_planned_start timestamptz,
    ADD COLUMN original_planned_end timestamptz,
    ADD CONSTRAINT exam_task_original_planned_chk CHECK (
        (original_planned_start IS NULL AND original_planned_end IS NULL)
        OR (original_planned_start IS NOT NULL AND original_planned_end IS NOT NULL
            AND original_planned_start < original_planned_end)
    );

UPDATE exam_task t
SET original_planned_start = (elem->>'serviceStart')::timestamptz,
    original_planned_end   = (elem->>'serviceEnd')::timestamptz
FROM booking_hold bh,
     LATERAL jsonb_array_elements(bh.canonical_plan->'items') AS elem
WHERE bh.tenant_id = t.tenant_id
  AND bh.id = t.hold_id
  AND (elem->>'itemId')::uuid = t.item_id
  AND elem ? 'serviceStart'
  AND elem ? 'serviceEnd'
  AND (elem->>'serviceStart')::timestamptz < (elem->>'serviceEnd')::timestamptz
  AND t.original_planned_start IS NULL;

-- 3. Institutional reviewed late/no-show demonstration rules (ADR-005 onsite r1: 5m late, 15m no-show review; unconfigured until reviewed)
CREATE TABLE tenant_fulfillment_policy (
    tenant_id uuid PRIMARY KEY REFERENCES tenant(id),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    reviewed boolean NOT NULL DEFAULT false,
    late_grace_seconds integer NOT NULL DEFAULT 300 CHECK (late_grace_seconds >= 0),
    no_show_review_seconds integer NOT NULL DEFAULT 900 CHECK (no_show_review_seconds >= late_grace_seconds),
    updated_by uuid NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- 4. Durable delay-impact scan cursor & progress (D-M06-01 §5: 32 sources/round, 64/page, 4 pages/round, restart-resumable)
CREATE TABLE exam_task_delay_scan (
    tenant_id uuid NOT NULL,
    source_task_id uuid NOT NULL,
    source_task_version bigint NOT NULL CHECK (source_task_version > 0),
    detection_cutoff timestamptz NOT NULL,
    predicted_end timestamptz NOT NULL,
    cursor_service_end timestamptz,
    cursor_task_id uuid,
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'COMPLETED')),
    lease_until timestamptz,
    fence bigint NOT NULL DEFAULT 0 CHECK (fence >= 0),
    pages_scanned integer NOT NULL DEFAULT 0 CHECK (pages_scanned >= 0),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, source_task_id),
    FOREIGN KEY (tenant_id, source_task_id) REFERENCES exam_task(tenant_id, id)
);

CREATE INDEX exam_task_delay_scan_due
    ON exam_task_delay_scan(state, updated_at, tenant_id, source_task_id)
    WHERE state = 'PENDING';

-- 5. Multi-source risk impact ledger (preserves multiple valid risk sources without overwriting, deduplicates by source version & kind)
CREATE TABLE exam_task_delay_impact (
    tenant_id uuid NOT NULL,
    target_task_id uuid NOT NULL,
    source_task_id uuid NOT NULL,
    source_task_version bigint NOT NULL CHECK (source_task_version > 0),
    impact_kind text NOT NULL CHECK (impact_kind IN ('PREDICTED_RISK', 'ACTUAL_CONFLICT')),
    subjects jsonb NOT NULL,
    extension_start timestamptz NOT NULL,
    extension_end timestamptz NOT NULL,
    detection_cutoff timestamptz NOT NULL,
    active boolean NOT NULL DEFAULT true,
    detected_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, target_task_id, source_task_id, source_task_version, impact_kind),
    CHECK (extension_start < extension_end),
    FOREIGN KEY (tenant_id, target_task_id) REFERENCES exam_task(tenant_id, id),
    FOREIGN KEY (tenant_id, source_task_id) REFERENCES exam_task(tenant_id, id)
);

CREATE INDEX exam_task_delay_impact_target
    ON exam_task_delay_impact(tenant_id, target_task_id)
    WHERE active;

-- 6. Staff waiting/in-service task queue index
CREATE INDEX exam_task_dept_status
    ON exam_task(tenant_id, department_id, status, id);
