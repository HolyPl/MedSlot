-- D-M08-03 r1 (ADR-007 & ADR-008 limited decisions ACCEPTED 2026-12-26):
-- Forward-only migration on top of V53.
-- Extends agent_run and agent_tool_execution for isolated patient new-order booking execution,
-- and adds agent_booking_action for one-time bound authorization grants (H / C) with immutable bindings.

-- 1. Extend agent_run with explicit booking execution phases, source read-only run binding, and stage tracking.
ALTER TABLE agent_run
    DROP CONSTRAINT IF EXISTS agent_run_phase_check,
    ADD CONSTRAINT agent_run_phase_check CHECK (phase IN (
        'CREATED', 'RUNNING', 'WAITING_TOOL', 'VERIFYING', 'WAITING_USER', 'SUSPENDED',
        'TRIAL_READY', 'PROVEN_INFEASIBLE', 'UNKNOWN', 'STOP_NO_PROGRESS',
        'BUDGET_EXCEEDED', 'CANCELLED', 'FAILED',
        'BOOKED', 'REJECTED', 'STALE', 'EXPIRED'
    ));

ALTER TABLE agent_run
    ADD COLUMN run_kind varchar(24) NOT NULL DEFAULT 'READ_ONLY'
        CHECK (run_kind IN ('READ_ONLY', 'BOOKING_EXECUTION')),
    ADD COLUMN source_run_id uuid NULL,
    ADD COLUMN booking_stage varchar(32) NULL
        CHECK (booking_stage IS NULL OR booking_stage IN (
            'PREPARING', 'WAIT_HOLD_AUTH', 'HOLD_INTENT', 'WAIT_CONFIRM_AUTH',
            'CONFIRM_INTENT', 'RECONCILING', 'BOOKED', 'REJECTED', 'STALE', 'EXPIRED', 'CANCELLED'
        )),
    ADD COLUMN stage_version bigint NOT NULL DEFAULT 1 CHECK (stage_version >= 1),
    ADD COLUMN prepared_group_id uuid NULL,
    ADD COLUMN prepared_plans_digest varchar(64) NULL
        CHECK (prepared_plans_digest IS NULL OR prepared_plans_digest ~ '^[0-9a-f]{64}$'),
    ADD COLUMN active_hold_id uuid NULL,
    ADD COLUMN booked_appointment_id uuid NULL,
    ADD CONSTRAINT fk_agent_run_source_run
        FOREIGN KEY (tenant_id, source_run_id) REFERENCES agent_run(tenant_id, id),
    ADD CONSTRAINT chk_agent_run_booking_kind
        CHECK ((run_kind = 'BOOKING_EXECUTION') = (source_run_id IS NOT NULL AND booking_stage IS NOT NULL));

CREATE INDEX ix_agent_run_source_run
    ON agent_run(tenant_id, source_run_id)
    WHERE source_run_id IS NOT NULL;

-- 2. Extend agent_tool_execution tool whitelist and add immutable server-assigned booking_key UUID for write tools.
ALTER TABLE agent_tool_execution
    DROP CONSTRAINT IF EXISTS agent_tool_execution_tool_name_check,
    ADD CONSTRAINT agent_tool_execution_tool_name_check CHECK (tool_name IN (
        'evaluate_read_only', 'PREPARE_BOOKING', 'CREATE_HOLD', 'CONFIRM', 'RELEASE_OWN_HOLD'
    )),
    ADD COLUMN booking_key uuid NULL,
    ADD CONSTRAINT chk_agent_tool_exec_booking_key CHECK (
        (tool_name = 'evaluate_read_only' AND booking_key IS NULL)
        OR (tool_name = 'PREPARE_BOOKING')
        OR (tool_name IN ('CREATE_HOLD', 'CONFIRM', 'RELEASE_OWN_HOLD') AND booking_key IS NOT NULL)
    );

CREATE UNIQUE INDEX ux_agent_tool_exec_booking_key
    ON agent_tool_execution(tenant_id, booking_key)
    WHERE booking_key IS NOT NULL;

-- 3. Bound one-time authorization & preparation action table (one row per PREPARE_BOOKING / CREATE_HOLD / CONFIRM / RELEASE_OWN_HOLD).
CREATE TABLE agent_booking_action (
    tenant_id      uuid         NOT NULL REFERENCES tenant(id),
    run_id         uuid         NOT NULL,
    action_id      varchar(128) NOT NULL,
    stage_version  bigint       NOT NULL CHECK (stage_version >= 1),
    source_run_id  uuid         NOT NULL,
    principal_id   uuid         NOT NULL,
    patient_id     uuid         NOT NULL,
    order_id       uuid         NOT NULL,
    order_revision bigint       NOT NULL CHECK (order_revision >= 1),
    action_type    varchar(32)  NOT NULL CHECK (action_type IN (
        'PREPARE_BOOKING', 'CREATE_HOLD', 'CONFIRM', 'RELEASE_OWN_HOLD'
    )),
    command_id     varchar(128) NOT NULL,
    request_digest varchar(64)  NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    plan_id        uuid         NULL,
    hold_id        uuid         NULL,
    binding_digest varchar(64)  NOT NULL CHECK (binding_digest ~ '^[0-9a-f]{64}$'),
    view_digest    varchar(64)  NOT NULL CHECK (view_digest ~ '^[0-9a-f]{64}$'),
    expires_at     timestamptz  NOT NULL,
    status         varchar(24)  NOT NULL CHECK (status IN (
        'AUTHORIZED', 'CONSUMED', 'REJECTED', 'EXPIRED', 'REVOKED', 'STALE'
    )),
    consumed_at    timestamptz  NULL,
    operation_key  varchar(64)  NOT NULL CHECK (operation_key ~ '^[0-9a-f]{64}$'),
    booking_key    uuid         NULL,
    result_ref     varchar(128) NULL,
    created_at     timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at     timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, run_id, action_id),
    UNIQUE (tenant_id, run_id, command_id),
    UNIQUE (tenant_id, run_id, stage_version, action_type),
    UNIQUE (tenant_id, operation_key),
    FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id),
    FOREIGN KEY (tenant_id, source_run_id) REFERENCES agent_run(tenant_id, id),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
    FOREIGN KEY (tenant_id, order_id) REFERENCES exam_order(tenant_id, id),
    FOREIGN KEY (tenant_id, plan_id) REFERENCES schedule_plan(tenant_id, id),
    FOREIGN KEY (tenant_id, hold_id) REFERENCES booking_hold(tenant_id, id),
    FOREIGN KEY (tenant_id, run_id, action_id) REFERENCES agent_tool_execution(tenant_id, run_id, action_id),
    CHECK (action_type <> 'CREATE_HOLD' OR (plan_id IS NOT NULL AND booking_key IS NOT NULL)),
    CHECK (action_type <> 'CONFIRM' OR (plan_id IS NOT NULL AND hold_id IS NOT NULL AND booking_key IS NOT NULL)),
    CHECK (action_type <> 'RELEASE_OWN_HOLD' OR (hold_id IS NOT NULL AND booking_key IS NOT NULL)),
    CHECK ((status = 'CONSUMED') = (consumed_at IS NOT NULL))
);

CREATE INDEX ix_agent_booking_action_run_stage
    ON agent_booking_action(tenant_id, run_id, stage_version, action_type);

CREATE OR REPLACE FUNCTION protect_agent_booking_action_bindings() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'agent_booking_action rows cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF NEW.stage_version IS DISTINCT FROM OLD.stage_version
       OR NEW.source_run_id IS DISTINCT FROM OLD.source_run_id
       OR NEW.principal_id IS DISTINCT FROM OLD.principal_id
       OR NEW.patient_id IS DISTINCT FROM OLD.patient_id
       OR NEW.order_id IS DISTINCT FROM OLD.order_id
       OR NEW.order_revision IS DISTINCT FROM OLD.order_revision
       OR NEW.action_type IS DISTINCT FROM OLD.action_type
       OR NEW.command_id IS DISTINCT FROM OLD.command_id
       OR NEW.request_digest IS DISTINCT FROM OLD.request_digest
       OR NEW.plan_id IS DISTINCT FROM OLD.plan_id
       OR NEW.hold_id IS DISTINCT FROM OLD.hold_id
       OR NEW.binding_digest IS DISTINCT FROM OLD.binding_digest
       OR NEW.view_digest IS DISTINCT FROM OLD.view_digest
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
       OR NEW.operation_key IS DISTINCT FROM OLD.operation_key
       OR NEW.booking_key IS DISTINCT FROM OLD.booking_key
    THEN
        RAISE EXCEPTION 'agent_booking_action binding fields are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER trg_agent_booking_action_immutable
    BEFORE UPDATE OR DELETE ON agent_booking_action
    FOR EACH ROW EXECUTE FUNCTION protect_agent_booking_action_bindings();
