-- D-M08-02 r1 (ADR-006 & ADR-007 limited decisions ACCEPTED 2026-12-25):
-- Forward-only migration on top of V52.
-- Adds tenant-isolated recoverable read-only Agent Session, Run, single-row fenced Job,
-- append-only Event & Checkpoint chain, START idempotency receipt, and Read-Only Tool Execution Ledger.

-- 1. Agent Session bound strictly to authenticated PATIENT principal + patient record.
CREATE TABLE agent_session (
    tenant_id    uuid        NOT NULL REFERENCES tenant(id),
    id           uuid        NOT NULL,
    principal_id uuid        NOT NULL,
    patient_id   uuid        NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id)
);

-- 2. Agent Run (semantic progress authority; multiple isolated runs allowed under one session).
CREATE TABLE agent_run (
    tenant_id          uuid        NOT NULL REFERENCES tenant(id),
    id                 uuid        NOT NULL,
    session_id         uuid        NOT NULL,
    principal_id       uuid        NOT NULL,
    patient_id         uuid        NOT NULL,
    order_id           uuid        NOT NULL,
    order_revision     bigint      NOT NULL CHECK (order_revision >= 1),
    phase              varchar(32) NOT NULL CHECK (phase IN (
        'CREATED', 'RUNNING', 'WAITING_TOOL', 'VERIFYING', 'WAITING_USER', 'SUSPENDED',
        'TRIAL_READY', 'PROVEN_INFEASIBLE', 'UNKNOWN', 'STOP_NO_PROGRESS',
        'BUDGET_EXCEEDED', 'CANCELLED', 'FAILED'
    )),
    resume_from_phase  varchar(32) NULL CHECK (resume_from_phase IS NULL OR resume_from_phase IN (
        'CREATED', 'RUNNING', 'WAITING_TOOL', 'VERIFYING', 'WAITING_USER'
    )),
    run_version        bigint      NOT NULL DEFAULT 1 CHECK (run_version >= 1),
    head_seq           bigint      NOT NULL DEFAULT 1 CHECK (head_seq >= 1),
    checkpoint_seq     bigint      NOT NULL DEFAULT 1 CHECK (checkpoint_seq >= 1),
    budget             jsonb       NOT NULL CHECK (jsonb_typeof(budget) = 'object'),
    pending_decision   jsonb       NULL CHECK (pending_decision IS NULL OR jsonb_typeof(pending_decision) = 'object'),
    waiting_expires_at timestamptz NULL,
    outcome_code       varchar(64) NULL,
    created_at         timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at         timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, session_id) REFERENCES agent_session(tenant_id, id),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
    FOREIGN KEY (tenant_id, order_id) REFERENCES exam_order(tenant_id, id),
    CHECK ((phase = 'SUSPENDED') = (resume_from_phase IS NOT NULL))
);

-- 3. START command deduplication per (tenant_id, session_id, command_id) so retries never create a second run.
CREATE TABLE agent_session_start_receipt (
    tenant_id      uuid         NOT NULL REFERENCES tenant(id),
    session_id     uuid         NOT NULL,
    command_id     varchar(128) NOT NULL,
    request_digest varchar(64)  NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    run_id         uuid         NOT NULL,
    created_at     timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, session_id, command_id),
    FOREIGN KEY (tenant_id, session_id) REFERENCES agent_session(tenant_id, id),
    FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id)
);

-- 4. Single-row execution authority job per AgentRun with Lease & Fencing Token.
CREATE TABLE agent_run_job (
    tenant_id   uuid         NOT NULL REFERENCES tenant(id),
    run_id      uuid         NOT NULL,
    state       varchar(16)  NOT NULL CHECK (state IN ('READY', 'LEASED', 'PARKED', 'DONE', 'DEAD')),
    priority    integer      NOT NULL DEFAULT 100,
    due_at      timestamptz  NOT NULL DEFAULT clock_timestamp(),
    owner       varchar(128) NULL,
    fence       bigint       NOT NULL DEFAULT 1 CHECK (fence >= 1),
    lease_until timestamptz  NULL,
    attempt     integer      NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    last_error  varchar(500) NULL,
    created_at  timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at  timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, run_id),
    FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id),
    CHECK ((state = 'LEASED') = (owner IS NOT NULL AND lease_until IS NOT NULL))
);

CREATE INDEX ix_agent_run_job_ready
    ON agent_run_job(due_at, priority, tenant_id, run_id)
    WHERE state = 'READY';

CREATE INDEX ix_agent_run_job_leased
    ON agent_run_job(lease_until, tenant_id, run_id)
    WHERE state = 'LEASED';

-- 5. Append-only AgentRun event log (external command idempotency + keyset pagination).
CREATE TABLE agent_run_event (
    tenant_id        uuid         NOT NULL REFERENCES tenant(id),
    run_id           uuid         NOT NULL,
    seq              bigint       NOT NULL CHECK (seq >= 1),
    kind             varchar(40)  NOT NULL,
    command_id       varchar(128) NULL,
    request_digest   varchar(64)  NULL CHECK (request_digest IS NULL OR request_digest ~ '^[0-9a-f]{64}$'),
    redacted_payload jsonb        NOT NULL CHECK (jsonb_typeof(redacted_payload) = 'object'),
    outcome_ref      varchar(128) NULL,
    created_at       timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, run_id, seq),
    FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id)
);

CREATE UNIQUE INDEX ux_agent_run_event_command
    ON agent_run_event(tenant_id, run_id, command_id)
    WHERE command_id IS NOT NULL;

-- 6. Append-only hash-chained Checkpoint table (<= 256 KiB enforced by application).
CREATE TABLE agent_checkpoint (
    tenant_id       uuid        NOT NULL REFERENCES tenant(id),
    run_id          uuid        NOT NULL,
    seq             bigint      NOT NULL CHECK (seq >= 1),
    schema_version  integer     NOT NULL CHECK (schema_version >= 1),
    previous_digest varchar(64) NOT NULL CHECK (previous_digest ~ '^[0-9a-f]{64}$'),
    state_digest    varchar(64) NOT NULL CHECK (state_digest ~ '^[0-9a-f]{64}$'),
    state           jsonb       NOT NULL CHECK (jsonb_typeof(state) = 'object'),
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, run_id, seq),
    FOREIGN KEY (tenant_id, run_id, seq) REFERENCES agent_run_event(tenant_id, run_id, seq)
);

CREATE OR REPLACE FUNCTION protect_agent_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'agent_run_event and agent_checkpoint are append-only' USING ERRCODE = '23514';
END $$;

CREATE TRIGGER trg_agent_run_event_append_only
    BEFORE UPDATE OR DELETE ON agent_run_event
    FOR EACH ROW EXECUTE FUNCTION protect_agent_append_only();

CREATE TRIGGER trg_agent_checkpoint_append_only
    BEFORE UPDATE OR DELETE ON agent_checkpoint
    FOR EACH ROW EXECUTE FUNCTION protect_agent_append_only();

-- 7. Read-Only Tool Execution Ledger (operation_key unique per tenant, fence-checked writes).
CREATE TABLE agent_tool_execution (
    tenant_id      uuid         NOT NULL REFERENCES tenant(id),
    run_id         uuid         NOT NULL,
    action_id      varchar(128) NOT NULL,
    operation_key  varchar(64)  NOT NULL CHECK (operation_key ~ '^[0-9a-f]{64}$'),
    tool_name      varchar(64)  NOT NULL CHECK (tool_name IN ('evaluate_read_only')),
    input_digest   varchar(64)  NOT NULL CHECK (input_digest ~ '^[0-9a-f]{64}$'),
    ir_version     bigint       NOT NULL CHECK (ir_version >= 1),
    context_digest varchar(64)  NOT NULL CHECK (context_digest ~ '^[0-9a-f]{64}$'),
    status         varchar(24)  NOT NULL CHECK (status IN ('INTENT', 'VERIFIED', 'UNKNOWN', 'STALE', 'CANCELLED')),
    attempt        integer      NOT NULL DEFAULT 1 CHECK (attempt >= 1),
    fence          bigint       NOT NULL CHECK (fence >= 1),
    result_ref     varchar(128) NULL,
    result_digest  varchar(64)  NULL CHECK (result_digest IS NULL OR result_digest ~ '^[0-9a-f]{64}$'),
    result_payload jsonb        NULL CHECK (result_payload IS NULL OR jsonb_typeof(result_payload) = 'object'),
    created_at     timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at     timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, run_id, action_id),
    UNIQUE (tenant_id, operation_key),
    FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run(tenant_id, id)
);
