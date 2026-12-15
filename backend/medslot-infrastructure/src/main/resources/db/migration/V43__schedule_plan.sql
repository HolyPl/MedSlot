-- D-M04-01A (ADR-002 patient self-booking limited decision ACCEPTED 2026-12-15):
-- Immutable persisted schedule_plan table with v3 canonical digests, single-active-group transitions
-- (VERIFIED -> SELECTED | SUPERSEDED), tenant-scoped composite foreign keys, and DB-level immutability trigger.
-- Existing V40 booking_hold rows remain intact without requiring synthetic schedule_plan backfills.

ALTER TABLE booking_hold
    ADD CONSTRAINT booking_hold_tenant_hold_plan_uq UNIQUE (tenant_id, id, plan_id);

CREATE TABLE schedule_plan (
    tenant_id uuid NOT NULL,
    id uuid NOT NULL,
    owner_principal_id uuid NOT NULL,
    patient_id uuid NOT NULL,
    order_id uuid NOT NULL,
    order_revision bigint NOT NULL CHECK (order_revision > 0),
    group_id uuid NOT NULL,
    rank int NOT NULL CHECK (rank >= 1 AND rank <= 5),
    plan_digest varchar(64) NOT NULL CHECK (plan_digest ~ '^[0-9a-f]{64}$'),
    format_version int NOT NULL CHECK (format_version >= 3),
    canonical_plan jsonb NOT NULL CHECK (jsonb_typeof(canonical_plan) = 'object'),
    constraints jsonb NOT NULL CHECK (jsonb_typeof(constraints) = 'object'),
    snapshot_digest varchar(64) NOT NULL CHECK (snapshot_digest ~ '^[0-9a-f]{64}$'),
    domain_id varchar(64) NOT NULL CHECK (domain_id ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    expires_at timestamptz NOT NULL CHECK (isfinite(expires_at) AND expires_at > created_at),
    state varchar(16) NOT NULL CHECK (state IN ('VERIFIED', 'SELECTED', 'SUPERSEDED')),
    selected_hold_id uuid,
    CHECK ((state = 'SELECTED') = (selected_hold_id IS NOT NULL)),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, group_id, rank),
    FOREIGN KEY (tenant_id, owner_principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
    FOREIGN KEY (tenant_id, order_id, order_revision) REFERENCES exam_order_revision(tenant_id, order_id, revision),
    FOREIGN KEY (tenant_id, selected_hold_id, id) REFERENCES booking_hold(tenant_id, id, plan_id)
);

CREATE INDEX schedule_plan_owner_order_group
    ON schedule_plan(tenant_id, patient_id, order_id, group_id, rank);

CREATE INDEX schedule_plan_verified_order
    ON schedule_plan(tenant_id, order_id, expires_at)
    WHERE state = 'VERIFIED';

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
        OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION 'schedule_plan content columns are immutable'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_schedule_plan_immutable
    BEFORE UPDATE ON schedule_plan
    FOR EACH ROW EXECUTE FUNCTION schedule_plan_enforce_immutable();
