-- D-M08-04 r1 (ADR-007 & ADR-008 agent-change limited decisions ACCEPTED 2026-12-26):
-- Forward-only migration on top of V55.
-- 1. Extends agent_run with CHANGE_EXECUTION run_kind, change stages/phases, and appointment/change bindings.
-- 2. Extends agent_tool_execution and agent_booking_action with PREPARE_CHANGE / RESCHEDULE / CANCEL_APPOINTMENT
--    and immutable appointment_id / change_id / source_digest bindings.
-- 3. Adds append-only agent_attempt_ticket table for persistent pre-TB reserve tickets (attempt_no 1..3, fence).
-- 4. Extends appointment_change with purpose = 'AGENT' and immutable agent_run_id FK for strict purpose isolation.

-- 1. Extend agent_run
ALTER TABLE agent_run
    DROP CONSTRAINT IF EXISTS agent_run_phase_check,
    ADD CONSTRAINT agent_run_phase_check CHECK (phase IN (
        'CREATED', 'RUNNING', 'WAITING_TOOL', 'VERIFYING', 'WAITING_USER', 'SUSPENDED',
        'TRIAL_READY', 'PROVEN_INFEASIBLE', 'UNKNOWN', 'STOP_NO_PROGRESS',
        'BUDGET_EXCEEDED', 'CANCELLED', 'FAILED',
        'BOOKED', 'REJECTED', 'STALE', 'EXPIRED',
        'NEEDS_CLARIFICATION', 'PREVIEW_READY', 'AWAITING_EXPLICIT_CONFIRMATION',
        'AUTHORIZED_INTENT', 'RECONCILING', 'CHANGE_APPLIED', 'STOPPED', 'CONFLICT'
    ));

DO $$
DECLARE c record;
BEGIN
    FOR c IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = (current_schema() || '.agent_run')::regclass
          AND contype = 'c'
          AND (conname IN ('chk_agent_run_booking_kind', 'agent_run_run_kind_check', 'agent_run_booking_stage_check')
               OR pg_get_constraintdef(oid) LIKE '%BOOKING_EXECUTION%'
               OR pg_get_constraintdef(oid) LIKE '%WAIT_HOLD_AUTH%')
    LOOP
        EXECUTE format('ALTER TABLE agent_run DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE agent_run
    ADD COLUMN appointment_id uuid NULL,
    ADD COLUMN change_id uuid NULL,
    ADD CONSTRAINT agent_run_run_kind_v56 CHECK (run_kind IN ('READ_ONLY', 'BOOKING_EXECUTION', 'CHANGE_EXECUTION')),
    ADD CONSTRAINT agent_run_booking_stage_v56 CHECK (
        booking_stage IS NULL OR booking_stage IN (
            'PREPARING', 'WAIT_HOLD_AUTH', 'HOLD_INTENT', 'WAIT_CONFIRM_AUTH',
            'CONFIRM_INTENT', 'RECONCILING', 'BOOKED', 'REJECTED', 'STALE', 'EXPIRED', 'CANCELLED',
            'INIT', 'NEEDS_CLARIFICATION', 'PREVIEW_READY', 'AWAITING_EXPLICIT_CONFIRMATION',
            'AUTHORIZED_INTENT', 'CHANGE_APPLIED', 'STOPPED', 'CONFLICT'
        )
    ),
    ADD CONSTRAINT fk_agent_run_appointment
        FOREIGN KEY (tenant_id, appointment_id) REFERENCES appointment(tenant_id, id),
    ADD CONSTRAINT fk_agent_run_change
        FOREIGN KEY (tenant_id, change_id) REFERENCES appointment_change(tenant_id, id),
    ADD CONSTRAINT chk_agent_run_kind_v56 CHECK (
        (run_kind = 'READ_ONLY' AND source_run_id IS NULL AND booking_stage IS NULL AND appointment_id IS NULL)
        OR (run_kind = 'BOOKING_EXECUTION' AND source_run_id IS NOT NULL AND booking_stage IS NOT NULL AND appointment_id IS NULL)
        OR (run_kind = 'CHANGE_EXECUTION' AND booking_stage IS NOT NULL AND appointment_id IS NOT NULL)
    );

CREATE INDEX ix_agent_run_appointment
    ON agent_run(tenant_id, appointment_id)
    WHERE appointment_id IS NOT NULL;

-- 2. Extend agent_tool_execution
ALTER TABLE agent_tool_execution
    DROP CONSTRAINT IF EXISTS agent_tool_execution_tool_name_check,
    DROP CONSTRAINT IF EXISTS chk_agent_tool_exec_booking_key,
    ADD CONSTRAINT agent_tool_execution_tool_name_v56 CHECK (tool_name IN (
        'evaluate_read_only', 'PREPARE_BOOKING', 'CREATE_HOLD', 'CONFIRM', 'RELEASE_OWN_HOLD',
        'PREPARE_CHANGE', 'RESCHEDULE', 'CANCEL_APPOINTMENT'
    )),
    ADD CONSTRAINT chk_agent_tool_exec_booking_key_v56 CHECK (
        (tool_name = 'evaluate_read_only' AND booking_key IS NULL)
        OR (tool_name IN ('PREPARE_BOOKING', 'PREPARE_CHANGE'))
        OR (tool_name IN ('CREATE_HOLD', 'CONFIRM', 'RELEASE_OWN_HOLD', 'RESCHEDULE', 'CANCEL_APPOINTMENT')
            AND booking_key IS NOT NULL)
    );

-- 3. Extend agent_booking_action
DO $$
DECLARE c record;
BEGIN
    FOR c IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = (current_schema() || '.agent_booking_action')::regclass
          AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%PREPARE_BOOKING%'
    LOOP
        EXECUTE format('ALTER TABLE agent_booking_action DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE agent_booking_action
    ALTER COLUMN source_run_id DROP NOT NULL,
    ADD COLUMN appointment_id uuid NULL,
    ADD COLUMN change_id uuid NULL,
    ADD COLUMN source_digest varchar(64) NULL CHECK (source_digest IS NULL OR source_digest ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT agent_booking_action_type_v56 CHECK (action_type IN (
        'PREPARE_BOOKING', 'CREATE_HOLD', 'CONFIRM', 'RELEASE_OWN_HOLD',
        'PREPARE_CHANGE', 'RESCHEDULE', 'CANCEL_APPOINTMENT'
    )),
    ADD CONSTRAINT fk_agent_booking_action_appointment
        FOREIGN KEY (tenant_id, appointment_id) REFERENCES appointment(tenant_id, id),
    ADD CONSTRAINT fk_agent_booking_action_change
        FOREIGN KEY (tenant_id, change_id) REFERENCES appointment_change(tenant_id, id),
    ADD CONSTRAINT chk_agent_booking_action_change_v56 CHECK (
        action_type NOT IN ('RESCHEDULE', 'CANCEL_APPOINTMENT')
        OR (appointment_id IS NOT NULL AND change_id IS NOT NULL AND booking_key IS NOT NULL AND source_digest IS NOT NULL)
    );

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
       OR NEW.auth_session_ref IS DISTINCT FROM OLD.auth_session_ref
       OR NEW.auth_session_expires_at IS DISTINCT FROM OLD.auth_session_expires_at
       OR NEW.expected_hold_version IS DISTINCT FROM OLD.expected_hold_version
       OR NEW.appointment_id IS DISTINCT FROM OLD.appointment_id
       OR NEW.change_id IS DISTINCT FROM OLD.change_id
       OR NEW.source_digest IS DISTINCT FROM OLD.source_digest
    THEN
        RAISE EXCEPTION 'agent_booking_action binding fields are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.business_attempts < OLD.business_attempts THEN
        RAISE EXCEPTION 'agent_booking_action.business_attempts cannot decrease' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

-- 4. Append-only persistent pre-TB attempt ticket table (§5)
CREATE TABLE agent_attempt_ticket (
    tenant_id  uuid         NOT NULL REFERENCES tenant(id),
    run_id     uuid         NOT NULL,
    action_id  varchar(128) NOT NULL,
    attempt_no integer      NOT NULL CHECK (attempt_no >= 1 AND attempt_no <= 3),
    fence      bigint       NOT NULL CHECK (fence >= 1),
    created_at timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, run_id, action_id, attempt_no),
    UNIQUE (tenant_id, run_id, action_id, fence),
    FOREIGN KEY (tenant_id, run_id, action_id)
        REFERENCES agent_booking_action(tenant_id, run_id, action_id)
);

CREATE OR REPLACE FUNCTION protect_agent_attempt_ticket_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'agent_attempt_ticket is strictly append-only' USING ERRCODE = '23514';
END $$;

CREATE TRIGGER trg_agent_attempt_ticket_append_only
    BEFORE UPDATE OR DELETE ON agent_attempt_ticket
    FOR EACH ROW EXECUTE FUNCTION protect_agent_attempt_ticket_append_only();

-- 5. Extend appointment_change with purpose = 'AGENT' and immutable agent_run_id FK (§3.5)
DO $$
DECLARE c record;
BEGIN
    FOR c IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = (current_schema() || '.appointment_change')::regclass
          AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%purpose%'
    LOOP
        EXECUTE format('ALTER TABLE appointment_change DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE appointment_change
    ADD COLUMN agent_run_id uuid NULL,
    ADD CONSTRAINT appointment_change_purpose_enum_v56 CHECK (purpose IN ('BOOKING', 'WAITLIST', 'RECOVERY', 'AGENT')),
    ADD CONSTRAINT appointment_change_purpose_v56 CHECK (
        (purpose = 'BOOKING' AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL
            AND recovery_review_id IS NULL AND recovery_commit_id IS NULL AND agent_run_id IS NULL)
        OR (purpose = 'WAITLIST' AND waitlist_entry_id IS NOT NULL AND waitlist_offer_id IS NOT NULL
            AND recovery_review_id IS NULL AND recovery_commit_id IS NULL AND agent_run_id IS NULL)
        OR (purpose = 'RECOVERY' AND recovery_review_id IS NOT NULL AND recovery_commit_id IS NOT NULL
            AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL AND agent_run_id IS NULL)
        OR (purpose = 'AGENT' AND agent_run_id IS NOT NULL
            AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL
            AND recovery_review_id IS NULL AND recovery_commit_id IS NULL)
    ),
    ADD CONSTRAINT fk_appointment_change_agent_run
        FOREIGN KEY (tenant_id, agent_run_id) REFERENCES agent_run(tenant_id, id);

CREATE INDEX ix_appointment_change_agent_run
    ON appointment_change(tenant_id, agent_run_id)
    WHERE agent_run_id IS NOT NULL;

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
       OR NEW.waitlist_offer_id IS DISTINCT FROM OLD.waitlist_offer_id
       OR NEW.recovery_review_id IS DISTINCT FROM OLD.recovery_review_id
       OR NEW.recovery_commit_id IS DISTINCT FROM OLD.recovery_commit_id
       OR NEW.agent_run_id IS DISTINCT FROM OLD.agent_run_id
    THEN
        RAISE EXCEPTION 'appointment_change immutable content cannot be modified' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
