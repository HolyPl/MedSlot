-- D-M07-02 r1: Recovery solve jobs, immutable top-3 verified recovery plans, and actor-bound incident receipts.
-- Forward-only migration on top of V49. Does NOT infer or backfill legacy receipt actors.

ALTER TABLE incident_receipt ADD COLUMN actor_principal_id uuid NULL;
ALTER TABLE incident_receipt DROP CONSTRAINT incident_receipt_operation_type_check;
ALTER TABLE incident_receipt
    ADD CONSTRAINT incident_receipt_operation_type_check
    CHECK (operation_type IN ('REPORT_INCIDENT', 'RECOVER_RESOURCE', 'GENERATE_RECOVERY_PLANS'));

CREATE TABLE recovery_solve_job (
    tenant_id                 uuid         NOT NULL REFERENCES tenant(id),
    id                        uuid         NOT NULL,
    group_id                  uuid         NOT NULL,
    generation                bigint       NOT NULL CHECK (generation >= 1),
    state                     varchar(24)  NOT NULL DEFAULT 'QUEUED'
        CHECK (state IN ('QUEUED', 'RUNNING', 'READY', 'PARTIAL', 'MANUAL_REQUIRED', 'UNKNOWN', 'STALE', 'SUPERSEDED')),
    attempt_count             integer      NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at           timestamptz  NOT NULL DEFAULT clock_timestamp(),
    fence                     bigint       NOT NULL DEFAULT 0 CHECK (fence >= 0),
    lease_until               timestamptz  NULL,
    t0_utc                    timestamptz  NULL,
    expires_at                timestamptz  NULL,
    facts_digest              varchar(64)  NULL,
    input_digest              varchar(64)  NULL,
    domain_digest             varchar(64)  NULL,
    proof_level               varchar(32)  NULL,
    scope_layers              integer      NOT NULL DEFAULT 0 CHECK (scope_layers >= 0),
    truncation_reason         varchar(500) NULL,
    status_reason             varchar(500) NULL,
    policy_version            varchar(32)  NOT NULL DEFAULT 'D-M07-02-r1',
    version_snapshot          jsonb        NULL,
    requested_by_principal_id uuid         NULL,
    trigger_source            varchar(24)  NOT NULL DEFAULT 'AUTO_INPUT_READY'
        CHECK (trigger_source IN ('AUTO_INPUT_READY', 'MANUAL_OPERATOR')),
    created_at                timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at                timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, group_id) REFERENCES incident_group(tenant_id, id)
);

CREATE UNIQUE INDEX ux_recovery_solve_job_active
    ON recovery_solve_job(tenant_id, group_id, generation)
    WHERE state IN ('QUEUED', 'RUNNING');

CREATE INDEX ix_recovery_solve_job_claim
    ON recovery_solve_job(state, next_attempt_at, lease_until)
    WHERE state IN ('QUEUED', 'RUNNING');

CREATE INDEX ix_recovery_solve_job_group
    ON recovery_solve_job(tenant_id, group_id, generation, created_at DESC);

CREATE TABLE recovery_plan (
    tenant_id              uuid        NOT NULL REFERENCES tenant(id),
    id                     uuid        NOT NULL,
    job_id                 uuid        NOT NULL,
    group_id               uuid        NOT NULL,
    generation             bigint      NOT NULL CHECK (generation >= 1),
    rank                   integer     NOT NULL CHECK (rank BETWEEN 1 AND 3),
    plan_digest            varchar(64) NOT NULL,
    change_signature       varchar(64) NOT NULL,
    recovered_appointments integer     NOT NULL DEFAULT 0 CHECK (recovered_appointments >= 0),
    damaged_appointments   integer     NOT NULL DEFAULT 0 CHECK (damaged_appointments >= 0),
    recovered_target_tasks integer     NOT NULL DEFAULT 0 CHECK (recovered_target_tasks >= 0),
    total_target_tasks     integer     NOT NULL DEFAULT 0 CHECK (total_target_tasks >= 0),
    changed_patients       integer     NOT NULL DEFAULT 0 CHECK (changed_patients >= 0),
    total_abs_shift_us     bigint      NOT NULL DEFAULT 0 CHECK (total_abs_shift_us >= 0),
    changed_resource_slots integer     NOT NULL DEFAULT 0 CHECK (changed_resource_slots >= 0),
    same_day_waiting_us    bigint      NOT NULL DEFAULT 0 CHECK (same_day_waiting_us >= 0),
    total_soft_penalty     bigint      NOT NULL DEFAULT 0 CHECK (total_soft_penalty >= 0),
    expires_at             timestamptz NOT NULL,
    assignments            jsonb       NOT NULL,
    unresolved_items       jsonb       NOT NULL DEFAULT '[]'::jsonb,
    metrics                jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at             timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, job_id, rank),
    FOREIGN KEY (tenant_id, job_id) REFERENCES recovery_solve_job(tenant_id, id),
    FOREIGN KEY (tenant_id, group_id) REFERENCES incident_group(tenant_id, id)
);

CREATE INDEX ix_recovery_plan_job ON recovery_plan(tenant_id, job_id, rank ASC);
