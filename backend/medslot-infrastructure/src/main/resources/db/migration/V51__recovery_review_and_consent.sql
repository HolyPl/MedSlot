-- D-M07-03A r1: Institutional recovery approval policy, operator recovery reviews,
-- per-patient independent consent records, and append-only idempotency/audit decisions.
-- Forward-only migration on top of V50. Stops at AUTHORIZED_PENDING_COMMIT (no booking mutation).

CREATE TABLE recovery_approval_policy (
    tenant_id      uuid        PRIMARY KEY REFERENCES tenant(id),
    enabled        boolean     NOT NULL DEFAULT false,
    policy_version bigint      NOT NULL DEFAULT 1 CHECK (policy_version >= 1),
    mode           varchar(32) NOT NULL DEFAULT 'ALL_CHANGES_REVIEWED'
        CHECK (mode IN ('ALL_CHANGES_REVIEWED')),
    updated_by     uuid        NULL,
    updated_at     timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE recovery_review (
    tenant_id                 uuid         NOT NULL REFERENCES tenant(id),
    id                        uuid         NOT NULL,
    group_id                  uuid         NOT NULL,
    generation                bigint       NOT NULL CHECK (generation >= 1),
    job_id                    uuid         NOT NULL,
    plan_id                   uuid         NOT NULL,
    auth_digest               varchar(64)  NOT NULL,
    facts_digest              varchar(64)  NOT NULL,
    domain_digest             varchar(64)  NOT NULL,
    plan_digest               varchar(64)  NOT NULL,
    version_snapshot          jsonb        NOT NULL,
    policy_version            bigint       NOT NULL CHECK (policy_version >= 1),
    initiated_by_principal_id uuid         NOT NULL,
    approved_by_principal_id  uuid         NULL,
    department_id             uuid         NOT NULL,
    scope_department_ids      jsonb        NOT NULL DEFAULT '[]'::jsonb,
    affected_patients         jsonb        NOT NULL DEFAULT '[]'::jsonb,
    status                    varchar(32)  NOT NULL
        CHECK (status IN (
            'SUBMITTED',
            'AWAITING_PATIENTS',
            'REJECTED',
            'WITHDRAWN',
            'AUTHORIZED_PENDING_COMMIT',
            'REVOKED',
            'DECLINED',
            'EXPIRED',
            'STALE'
        )),
    version                   bigint       NOT NULL DEFAULT 1 CHECK (version >= 1),
    expires_at                timestamptz  NOT NULL,
    reason_code               varchar(64)  NULL,
    reason_detail             varchar(500) NULL,
    created_at                timestamptz  NOT NULL DEFAULT clock_timestamp(),
    approved_at               timestamptz  NULL,
    authorized_at             timestamptz  NULL,
    closed_at                 timestamptz  NULL,
    updated_at                timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, plan_id),
    CHECK (approved_by_principal_id IS NULL OR approved_by_principal_id <> initiated_by_principal_id),
    FOREIGN KEY (tenant_id, group_id) REFERENCES incident_group(tenant_id, id),
    FOREIGN KEY (tenant_id, job_id) REFERENCES recovery_solve_job(tenant_id, id),
    FOREIGN KEY (tenant_id, plan_id) REFERENCES recovery_plan(tenant_id, id),
    FOREIGN KEY (tenant_id, department_id) REFERENCES department(tenant_id, id),
    FOREIGN KEY (tenant_id, initiated_by_principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, approved_by_principal_id) REFERENCES principal(tenant_id, id)
);

CREATE UNIQUE INDEX ux_recovery_review_active_group
    ON recovery_review(tenant_id, group_id)
    WHERE status IN ('SUBMITTED', 'AWAITING_PATIENTS', 'AUTHORIZED_PENDING_COMMIT');

CREATE INDEX ix_recovery_review_list
    ON recovery_review(tenant_id, status, created_at DESC, id DESC);

CREATE TABLE recovery_consent (
    tenant_id               uuid         NOT NULL REFERENCES tenant(id),
    id                      uuid         NOT NULL,
    review_id               uuid         NOT NULL,
    patient_id              uuid         NOT NULL,
    request_id              uuid         NOT NULL,
    view_digest             varchar(64)  NOT NULL,
    patient_view            jsonb        NOT NULL,
    decision                varchar(24)  NOT NULL DEFAULT 'PENDING'
        CHECK (decision IN ('PENDING', 'ACCEPTED', 'DECLINED', 'REVOKED', 'SUPERSEDED', 'EXPIRED')),
    version                 bigint       NOT NULL DEFAULT 1 CHECK (version >= 1),
    decided_by_principal_id uuid         NULL,
    decided_at              timestamptz  NULL,
    reason_code             varchar(64)  NULL,
    reason_detail           varchar(500) NULL,
    created_at              timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at              timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, review_id, patient_id),
    UNIQUE (tenant_id, request_id),
    FOREIGN KEY (tenant_id, review_id) REFERENCES recovery_review(tenant_id, id),
    FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
    FOREIGN KEY (tenant_id, decided_by_principal_id) REFERENCES principal(tenant_id, id)
);

CREATE INDEX ix_recovery_consent_patient_list
    ON recovery_consent(tenant_id, patient_id, decision, created_at DESC, id DESC);

CREATE TABLE recovery_decision (
    tenant_id             uuid         NOT NULL REFERENCES tenant(id),
    principal_id          uuid         NOT NULL,
    operation_type        varchar(40)  NOT NULL
        CHECK (operation_type IN (
            'SUBMIT_RECOVERY_REVIEW',
            'APPROVE_RECOVERY_REVIEW',
            'REJECT_RECOVERY_REVIEW',
            'WITHDRAW_RECOVERY_REVIEW',
            'REVOKE_RECOVERY_REVIEW',
            'ACCEPT_RECOVERY_CONSENT',
            'DECLINE_RECOVERY_CONSENT',
            'REVOKE_RECOVERY_CONSENT'
        )),
    idempotency_key       varchar(128) NOT NULL,
    request_digest        varchar(64)  NOT NULL,
    review_id             uuid         NULL,
    consent_id            uuid         NULL,
    auth_or_view_digest   varchar(64)  NULL,
    action                varchar(32)  NOT NULL,
    object_version_before bigint       NULL,
    object_version_after  bigint       NULL,
    decision_version      bigint       NULL,
    reason_code           varchar(64)  NULL,
    http_status           integer      NOT NULL,
    response_body         jsonb        NOT NULL,
    created_at            timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, principal_id, operation_type, idempotency_key),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, review_id) REFERENCES recovery_review(tenant_id, id),
    FOREIGN KEY (tenant_id, consent_id) REFERENCES recovery_consent(tenant_id, id)
);
