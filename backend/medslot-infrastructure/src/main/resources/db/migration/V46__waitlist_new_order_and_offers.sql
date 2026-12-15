-- D-M05-01 r1 (ADR-005 waitlist limited decision r1 ACCEPTED 2026-12-15):
-- Forward incremental migration on top of V45.
-- 1. Extends schedule_plan with purpose ('BOOKING' | 'WAITLIST') and immutable waitlist bindings
--    so waitlist plans never supersede normal booking plans and cannot be bypassed via ordinary Hold/Confirm APIs.
-- 2. Extends booking_hold with REVOKED terminal state + revocation_reason so declined/withdrawn/invalidated
--    waitlist holds never impersonate time-expiry EXPIRED.
-- 3. Adds waitlist_tenant_seq, waitlist_entry, waitlist_entry_item, waitlist_chain, waitlist_work,
--    waitlist_offer, and waitlist_receipt with strict tenant composite FKs, unique guards, and indexes.
-- Note: Does NOT alter ordinary resource_allocation/hold_item exclusion boundaries (deferred to D-M05-02).

-- 1. Extend schedule_plan with purpose isolation and waitlist bindings.
ALTER TABLE schedule_plan
    ADD COLUMN purpose varchar(16) NOT NULL DEFAULT 'BOOKING' CHECK (purpose IN ('BOOKING', 'WAITLIST')),
    ADD COLUMN waitlist_entry_id uuid,
    ADD COLUMN waitlist_offer_id uuid,
    ADD CONSTRAINT schedule_plan_waitlist_binding_v46 CHECK (
        (purpose = 'BOOKING' AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL)
        OR (purpose = 'WAITLIST' AND waitlist_entry_id IS NOT NULL AND waitlist_offer_id IS NOT NULL)
    );

CREATE OR REPLACE FUNCTION schedule_plan_enforce_immutable() RETURNS trigger AS $$
BEGIN
    IF OLD.state <> 'VERIFIED' THEN
        RAISE EXCEPTION 'schedule_plan transition forbidden from terminal state %', OLD.state
            USING ERRCODE = '23514';
    END IF;
    IF NEW.state NOT IN ('SELECTED', 'SUPERSEDED') THEN
        RAISE EXCEPTION 'schedule_plan invalid target state %', NEW.state
            USING ERRCODE = '23514';
    END IF;
    IF NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
        OR NEW.id IS DISTINCT FROM OLD.id
        OR NEW.owner_principal_id IS DISTINCT FROM OLD.owner_principal_id
        OR NEW.patient_id IS DISTINCT FROM OLD.patient_id
        OR NEW.order_id IS DISTINCT FROM OLD.order_id
        OR NEW.order_revision IS DISTINCT FROM OLD.order_revision
        OR NEW.group_id IS DISTINCT FROM OLD.group_id
        OR NEW.rank IS DISTINCT FROM OLD.rank
        OR NEW.plan_digest IS DISTINCT FROM OLD.plan_digest
        OR NEW.format_version IS DISTINCT FROM OLD.format_version
        OR NEW.canonical_plan IS DISTINCT FROM OLD.canonical_plan
        OR NEW.constraints IS DISTINCT FROM OLD.constraints
        OR NEW.snapshot_digest IS DISTINCT FROM OLD.snapshot_digest
        OR NEW.domain_id IS DISTINCT FROM OLD.domain_id
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
        OR NEW.purpose IS DISTINCT FROM OLD.purpose
        OR NEW.waitlist_entry_id IS DISTINCT FROM OLD.waitlist_entry_id
        OR NEW.waitlist_offer_id IS DISTINCT FROM OLD.waitlist_offer_id THEN
        RAISE EXCEPTION 'schedule_plan content columns are immutable'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

-- 2. Extend booking_hold with REVOKED terminal state (preserving EXPIRED for true time-expiry).
ALTER TABLE booking_hold
    DROP CONSTRAINT booking_hold_state_v41,
    DROP CONSTRAINT booking_hold_released_v41;

ALTER TABLE booking_hold
    ADD COLUMN revocation_reason varchar(256) CHECK (revocation_reason IS NULL OR length(btrim(revocation_reason)) > 0),
    ADD CONSTRAINT booking_hold_state_v46 CHECK (state IN ('HELD', 'CONFIRMED', 'EXPIRED', 'REVOKED')),
    ADD CONSTRAINT booking_hold_released_v46 CHECK ((state IN ('EXPIRED', 'REVOKED')) = (released_at IS NOT NULL)),
    ADD CONSTRAINT booking_hold_revocation_v46 CHECK ((state = 'REVOKED') = (revocation_reason IS NOT NULL));

-- 3. Per-tenant monotonic queue sequence counter (updated strictly inside tenant root lock).
CREATE TABLE waitlist_tenant_seq (
    tenant_id uuid PRIMARY KEY REFERENCES tenant(id),
    last_seq bigint NOT NULL DEFAULT 0 CHECK (last_seq >= 0)
);

-- 4. Waitlist entry (NEW mode in D-M05-01; CHANGE columns reserved for D-M05-02 compatibility).
CREATE TABLE waitlist_entry (
    tenant_id uuid NOT NULL,
    id uuid NOT NULL,
    patient_id uuid NOT NULL,
    authorizing_principal_id uuid NOT NULL,
    order_id uuid NOT NULL,
    order_revision bigint NOT NULL CHECK (order_revision > 0),
    mode varchar(16) NOT NULL CHECK (mode IN ('NEW', 'CHANGE')),
    source_appointment_id uuid,
    source_appointment_version bigint CHECK (source_appointment_version IS NULL OR source_appointment_version > 0),
    target_item_ids jsonb NOT NULL CHECK (jsonb_typeof(target_item_ids) = 'array'),
    constraints jsonb NOT NULL CHECK (jsonb_typeof(constraints) = 'object'),
    constraint_digest varchar(64) NOT NULL CHECK (constraint_digest ~ '^[0-9a-f]{64}$'),
    notice_seconds int NOT NULL DEFAULT 0 CHECK (notice_seconds >= 0 AND notice_seconds <= 86400 * 30),
    allow_substitution boolean NOT NULL DEFAULT false,
    authorized_priority int NOT NULL DEFAULT 0 CHECK (authorized_priority >= 0 AND authorized_priority <= 999999999),
    priority_source_version bigint NOT NULL DEFAULT 0 CHECK (priority_source_version >= 0),
    registered_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(registered_at)),
    original_seq bigint NOT NULL CHECK (original_seq > 0),
    queue_seq bigint NOT NULL CHECK (queue_seq >= original_seq),
    state varchar(16) NOT NULL CHECK (state IN ('WAITING', 'INVITED', 'FULFILLED', 'WITHDRAWN', 'INVALID')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    last_match_reason varchar(256),
    last_checked_at timestamptz CHECK (last_checked_at IS NULL OR isfinite(last_checked_at)),
    invalid_reason varchar(256),
    terminal_at timestamptz CHECK (terminal_at IS NULL OR isfinite(terminal_at)),
    CHECK ((mode = 'NEW' AND source_appointment_id IS NULL AND source_appointment_version IS NULL)
        OR (mode = 'CHANGE' AND source_appointment_id IS NOT NULL AND source_appointment_version IS NOT NULL)),
    CHECK ((state IN ('FULFILLED', 'WITHDRAWN', 'INVALID')) = (terminal_at IS NOT NULL)),
    CHECK ((state = 'INVALID') = (invalid_reason IS NOT NULL)),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
    FOREIGN KEY (tenant_id, authorizing_principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, order_id, order_revision) REFERENCES exam_order_revision(tenant_id, order_id, revision)
);

CREATE UNIQUE INDEX waitlist_entry_active_order
    ON waitlist_entry(tenant_id, order_id)
    WHERE state IN ('WAITING', 'INVITED');

CREATE INDEX waitlist_entry_patient_history
    ON waitlist_entry(tenant_id, patient_id, registered_at DESC, id DESC);

CREATE INDEX waitlist_entry_active_queue
    ON waitlist_entry(tenant_id, authorized_priority DESC, queue_seq ASC, id ASC)
    WHERE state = 'WAITING';

-- 5. Per-item search conditions for conservative pre-filtering by exam_item & date range.
CREATE TABLE waitlist_entry_item (
    tenant_id uuid NOT NULL,
    entry_id uuid NOT NULL,
    item_id uuid NOT NULL,
    exam_item_id uuid NOT NULL,
    earliest_date date NOT NULL,
    latest_date date NOT NULL CHECK (latest_date >= earliest_date),
    allowed_windows jsonb NOT NULL CHECK (jsonb_typeof(allowed_windows) = 'array'),
    required_equipment_ids jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(required_equipment_ids) = 'array'),
    required_staff_ids jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(required_staff_ids) = 'array'),
    PRIMARY KEY (tenant_id, entry_id, item_id),
    FOREIGN KEY (tenant_id, entry_id) REFERENCES waitlist_entry(tenant_id, id) ON DELETE CASCADE,
    FOREIGN KEY (tenant_id, exam_item_id) REFERENCES exam_item(tenant_id, id)
);

CREATE INDEX waitlist_entry_item_filter
    ON waitlist_entry_item(tenant_id, exam_item_id, earliest_date, latest_date);

-- 6. Chain root row (serializes chain budgets: max 5 reschedules, max 16 offers, max 256 checks).
CREATE TABLE waitlist_chain (
    tenant_id uuid NOT NULL,
    chain_id uuid NOT NULL,
    root_release_key varchar(200) NOT NULL,
    next_opp_seq int NOT NULL DEFAULT 1 CHECK (next_opp_seq >= 1),
    successful_reschedules int NOT NULL DEFAULT 0 CHECK (successful_reschedules >= 0 AND successful_reschedules <= 5),
    total_offers_created int NOT NULL DEFAULT 0 CHECK (total_offers_created >= 0 AND total_offers_created <= 16),
    total_entries_checked int NOT NULL DEFAULT 0 CHECK (total_entries_checked >= 0),
    stop_reason varchar(256),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    PRIMARY KEY (tenant_id, chain_id),
    UNIQUE (tenant_id, root_release_key),
    FOREIGN KEY (tenant_id) REFERENCES tenant(id)
);

-- 7. Durable waitlist matching work item with Lease + Fencing Token + logical release_key dedup.
CREATE TABLE waitlist_work (
    tenant_id uuid NOT NULL,
    id uuid NOT NULL,
    release_key varchar(200) NOT NULL,
    source_kind varchar(32) NOT NULL CHECK (source_kind IN ('CHANGE_RELEASE', 'HOLD_EXPIRED', 'OFFER_CONTINUATION')),
    source_id uuid NOT NULL,
    source_version bigint NOT NULL CHECK (source_version >= 0),
    release_payload jsonb NOT NULL CHECK (jsonb_typeof(release_payload) = 'object'),
    release_digest varchar(64) NOT NULL CHECK (release_digest ~ '^[0-9a-f]{64}$'),
    chain_id uuid NOT NULL,
    depth int NOT NULL DEFAULT 0 CHECK (depth >= 0 AND depth <= 5),
    opp_seq int NOT NULL DEFAULT 1 CHECK (opp_seq >= 1),
    registration_watermark bigint NOT NULL CHECK (registration_watermark >= 0),
    cursor_priority int,
    cursor_seq bigint,
    cursor_entry_id uuid,
    state varchar(16) NOT NULL CHECK (state IN ('READY', 'RUNNING', 'COMPLETED', 'INCOMPLETE', 'FAILED')),
    attempt int NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    next_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(next_at)),
    lease_until timestamptz CHECK (lease_until IS NULL OR isfinite(lease_until)),
    fence bigint NOT NULL DEFAULT 0 CHECK (fence >= 0),
    result_offer_id uuid,
    stop_reason varchar(256),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(updated_at)),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, release_key),
    FOREIGN KEY (tenant_id, chain_id) REFERENCES waitlist_chain(tenant_id, chain_id)
);

CREATE INDEX waitlist_work_claimable
    ON waitlist_work(next_at, id)
    WHERE state IN ('READY', 'RUNNING');

-- 8. Exclusive timed waitlist offer (at most 1 PENDING per entry, 1 per work, 1 per (chain, entry), unique hold_id).
CREATE TABLE waitlist_offer (
    tenant_id uuid NOT NULL,
    id uuid NOT NULL,
    entry_id uuid NOT NULL,
    entry_version bigint NOT NULL CHECK (entry_version > 0),
    work_id uuid NOT NULL,
    chain_id uuid NOT NULL,
    plan_id uuid NOT NULL,
    plan_digest varchar(64) NOT NULL CHECK (plan_digest ~ '^[0-9a-f]{64}$'),
    hold_id uuid,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    expires_at timestamptz NOT NULL CHECK (isfinite(expires_at) AND expires_at > created_at),
    state varchar(16) NOT NULL CHECK (state IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'WITHDRAWN', 'INVALIDATED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    terminal_at timestamptz CHECK (terminal_at IS NULL OR isfinite(terminal_at)),
    terminal_reason varchar(256),
    result_appointment_id uuid,
    result_appointment_version bigint CHECK (result_appointment_version IS NULL OR result_appointment_version > 0),
    CHECK ((state <> 'PENDING') = (terminal_at IS NOT NULL)),
    CHECK ((state = 'ACCEPTED') = (result_appointment_id IS NOT NULL)),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, work_id),
    UNIQUE (tenant_id, chain_id, entry_id),
    FOREIGN KEY (tenant_id, entry_id) REFERENCES waitlist_entry(tenant_id, id),
    FOREIGN KEY (tenant_id, work_id) REFERENCES waitlist_work(tenant_id, id),
    FOREIGN KEY (tenant_id, chain_id) REFERENCES waitlist_chain(tenant_id, chain_id),
    FOREIGN KEY (tenant_id, plan_id) REFERENCES schedule_plan(tenant_id, id),
    FOREIGN KEY (tenant_id, hold_id) REFERENCES booking_hold(tenant_id, id)
);

CREATE UNIQUE INDEX waitlist_offer_pending_entry
    ON waitlist_offer(tenant_id, entry_id)
    WHERE state = 'PENDING';

CREATE UNIQUE INDEX waitlist_offer_hold_uq
    ON waitlist_offer(tenant_id, hold_id)
    WHERE hold_id IS NOT NULL;

CREATE INDEX waitlist_offer_due
    ON waitlist_offer(expires_at, id)
    WHERE state = 'PENDING';

-- 9. Lightweight idempotent receipt table for waitlist HTTP mutations (does not require non-null hold_id).
CREATE TABLE waitlist_receipt (
    tenant_id uuid NOT NULL,
    principal_id uuid NOT NULL,
    operation_type varchar(32) NOT NULL CHECK (operation_type IN ('CREATE_ENTRY', 'WITHDRAW_ENTRY', 'ACCEPT_OFFER', 'DECLINE_OFFER')),
    idempotency_key uuid NOT NULL,
    request_digest varchar(64) NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    resource_id uuid NOT NULL,
    resource_version bigint NOT NULL CHECK (resource_version > 0),
    response_payload jsonb NOT NULL CHECK (jsonb_typeof(response_payload) = 'object'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    PRIMARY KEY (tenant_id, principal_id, operation_type, idempotency_key),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id)
);
