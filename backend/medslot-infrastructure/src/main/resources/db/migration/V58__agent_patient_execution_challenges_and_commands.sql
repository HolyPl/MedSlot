-- D-M08-06 r1 (ADR006/007/008 #patient-execution ACCEPTED 2026-12-27):
-- 1. Extend schedule_plan with 'AGENT' purpose & immutable agent_run_id isolation so ordinary Hold
--    cannot consume AGENT-prepared plans, while preserving all existing V43/V46 BOOKING/WAITLIST rows.
-- 2. Add agent_execution_challenge for immutable, single-active-OPEN, server-expiring H/C/G challenges.
-- 3. Add agent_execution_command for tenant+principal+idempotency_key atomic replay without raw utterances/tokens.

ALTER TABLE schedule_plan
    DROP CONSTRAINT IF EXISTS schedule_plan_purpose_check,
    DROP CONSTRAINT IF EXISTS schedule_plan_waitlist_binding_v46;

ALTER TABLE schedule_plan
    ADD COLUMN agent_run_id uuid,
    ADD CONSTRAINT schedule_plan_purpose_v58
        CHECK (purpose IN ('BOOKING', 'WAITLIST', 'AGENT')),
    ADD CONSTRAINT schedule_plan_binding_v58 CHECK (
        (purpose = 'BOOKING' AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL AND agent_run_id IS NULL)
        OR (purpose = 'WAITLIST' AND waitlist_entry_id IS NOT NULL AND waitlist_offer_id IS NOT NULL AND agent_run_id IS NULL)
        OR (purpose = 'AGENT' AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL AND agent_run_id IS NOT NULL)
    ),
    ADD CONSTRAINT schedule_plan_agent_run_fk
        FOREIGN KEY (tenant_id, agent_run_id) REFERENCES agent_run(tenant_id, id);

CREATE INDEX ix_schedule_plan_agent_run
    ON schedule_plan(tenant_id, agent_run_id)
    WHERE agent_run_id IS NOT NULL;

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
        OR NEW.waitlist_offer_id IS DISTINCT FROM OLD.waitlist_offer_id
        OR NEW.agent_run_id IS DISTINCT FROM OLD.agent_run_id THEN
        RAISE EXCEPTION 'schedule_plan content columns are immutable'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TABLE agent_execution_challenge (
    tenant_id uuid NOT NULL,
    id uuid NOT NULL,
    run_id uuid NOT NULL,
    stage_version bigint NOT NULL CHECK (stage_version > 0),
    action varchar(24) NOT NULL CHECK (action IN ('CREATE_HOLD', 'CONFIRM', 'RESCHEDULE', 'CANCEL')),
    option_kind varchar(16) NOT NULL CHECK (option_kind IN ('PLAN', 'HOLD', 'CHANGE')),
    plan_id uuid,
    hold_id uuid,
    change_id uuid,
    object_version bigint NOT NULL CHECK (object_version >= 0),
    view_digest varchar(64) NOT NULL CHECK (view_digest ~ '^[0-9a-f]{64}$'),
    action_digest varchar(64) NOT NULL CHECK (action_digest ~ '^[0-9a-f]{64}$'),
    binding_digest varchar(64) NOT NULL CHECK (binding_digest ~ '^[0-9a-f]{64}$'),
    display_view jsonb NOT NULL CHECK (jsonb_typeof(display_view) = 'object'),
    expires_at timestamptz NOT NULL CHECK (isfinite(expires_at)),
    state varchar(16) NOT NULL CHECK (state IN ('OPEN', 'ACCEPTED', 'REJECTED', 'SUPERSEDED', 'EXPIRED')),
    booking_action_id uuid,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(updated_at)),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id),
    FOREIGN KEY (tenant_id, plan_id) REFERENCES schedule_plan(tenant_id, id),
    FOREIGN KEY (tenant_id, hold_id) REFERENCES booking_hold(tenant_id, id),
    FOREIGN KEY (tenant_id, change_id) REFERENCES appointment_change(tenant_id, id),
    CHECK (
        (option_kind = 'PLAN' AND plan_id IS NOT NULL AND hold_id IS NULL AND change_id IS NULL AND action = 'CREATE_HOLD')
        OR (option_kind = 'HOLD' AND plan_id IS NULL AND hold_id IS NOT NULL AND change_id IS NULL AND action = 'CONFIRM')
        OR (option_kind = 'CHANGE' AND plan_id IS NULL AND hold_id IS NULL AND change_id IS NOT NULL AND action IN ('RESCHEDULE', 'CANCEL'))
    )
);

CREATE UNIQUE INDEX uq_agent_execution_challenge_open
    ON agent_execution_challenge(tenant_id, run_id)
    WHERE state = 'OPEN';

CREATE INDEX ix_agent_execution_challenge_run
    ON agent_execution_challenge(tenant_id, run_id, created_at DESC);

CREATE OR REPLACE FUNCTION agent_execution_challenge_enforce_immutable() RETURNS trigger AS $$
BEGIN
    IF OLD.state <> 'OPEN' THEN
        RAISE EXCEPTION 'agent_execution_challenge cannot transition from terminal state %', OLD.state
            USING ERRCODE = '23514';
    END IF;
    IF NEW.state NOT IN ('ACCEPTED', 'REJECTED', 'SUPERSEDED', 'EXPIRED') THEN
        RAISE EXCEPTION 'agent_execution_challenge invalid target state %', NEW.state
            USING ERRCODE = '23514';
    END IF;
    IF NEW.tenant_id IS DISTINCT FROM OLD.tenant_id
        OR NEW.id IS DISTINCT FROM OLD.id
        OR NEW.run_id IS DISTINCT FROM OLD.run_id
        OR NEW.stage_version IS DISTINCT FROM OLD.stage_version
        OR NEW.action IS DISTINCT FROM OLD.action
        OR NEW.option_kind IS DISTINCT FROM OLD.option_kind
        OR NEW.plan_id IS DISTINCT FROM OLD.plan_id
        OR NEW.hold_id IS DISTINCT FROM OLD.hold_id
        OR NEW.change_id IS DISTINCT FROM OLD.change_id
        OR NEW.object_version IS DISTINCT FROM OLD.object_version
        OR NEW.view_digest IS DISTINCT FROM OLD.view_digest
        OR NEW.action_digest IS DISTINCT FROM OLD.action_digest
        OR NEW.binding_digest IS DISTINCT FROM OLD.binding_digest
        OR NEW.display_view IS DISTINCT FROM OLD.display_view
        OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
        OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'agent_execution_challenge binding columns are immutable'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_agent_execution_challenge_immutable
    BEFORE UPDATE ON agent_execution_challenge
    FOR EACH ROW EXECUTE FUNCTION agent_execution_challenge_enforce_immutable();

CREATE TABLE agent_execution_command (
    tenant_id uuid NOT NULL,
    principal_id uuid NOT NULL,
    idempotency_key uuid NOT NULL,
    request_digest varchar(64) NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    origin_auth_session_ref uuid NOT NULL,
    command_kind varchar(32) NOT NULL CHECK (command_kind IN (
        'PREPARE_BOOKING', 'PREPARE_CHANGE', 'ISSUE_CHALLENGE', 'DECIDE_CHALLENGE', 'CONTROL_STOP', 'CONTROL_RECOVER'
    )),
    run_id uuid,
    challenge_id uuid,
    outcome_ref varchar(64),
    http_status int NOT NULL CHECK (http_status >= 200 AND http_status < 600),
    response_stage varchar(32) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(created_at)),
    PRIMARY KEY (tenant_id, principal_id, idempotency_key),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id)
);

CREATE INDEX ix_agent_execution_command_run
    ON agent_execution_command(tenant_id, run_id)
    WHERE run_id IS NOT NULL;
