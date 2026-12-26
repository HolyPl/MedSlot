-- D-M07-03B r1: Multi-appointment atomic recovery publish (COMMITTED review state, RECOVERY appointment_change),
-- incident-scoped manual recovery cases & append-only actions, and incident resolution receipts.
-- Forward-only migration on top of V51.

-- 1. Extend recovery_review with COMMITTED terminal state & single-consumption commit binding.
ALTER TABLE recovery_review DROP CONSTRAINT recovery_review_status_check;
ALTER TABLE recovery_review
    ADD COLUMN commit_id                 uuid        NULL,
    ADD COLUMN committed_at              timestamptz NULL,
    ADD COLUMN committed_by_principal_id uuid        NULL,
    ADD CONSTRAINT recovery_review_status_v52 CHECK (status IN (
        'SUBMITTED', 'AWAITING_PATIENTS', 'REJECTED', 'WITHDRAWN',
        'AUTHORIZED_PENDING_COMMIT', 'COMMITTED', 'REVOKED', 'DECLINED', 'EXPIRED', 'STALE'
    )),
    ADD CONSTRAINT recovery_review_committed_v52 CHECK (
        (status <> 'COMMITTED')
        OR (commit_id IS NOT NULL AND committed_at IS NOT NULL AND committed_by_principal_id IS NOT NULL)
    ),
    ADD FOREIGN KEY (tenant_id, committed_by_principal_id) REFERENCES principal(tenant_id, id);

CREATE UNIQUE INDEX ux_recovery_review_commit_id
    ON recovery_review(tenant_id, commit_id)
    WHERE commit_id IS NOT NULL;

-- 2. Extend recovery_decision operation_type with COMMIT_RECOVERY_REVIEW.
ALTER TABLE recovery_decision DROP CONSTRAINT recovery_decision_operation_type_check;
ALTER TABLE recovery_decision
    ADD CONSTRAINT recovery_decision_operation_type_v52 CHECK (operation_type IN (
        'SUBMIT_RECOVERY_REVIEW',
        'APPROVE_RECOVERY_REVIEW',
        'REJECT_RECOVERY_REVIEW',
        'WITHDRAW_RECOVERY_REVIEW',
        'REVOKE_RECOVERY_REVIEW',
        'COMMIT_RECOVERY_REVIEW',
        'ACCEPT_RECOVERY_CONSENT',
        'DECLINE_RECOVERY_CONSENT',
        'REVOKE_RECOVERY_CONSENT'
    ));

-- 3. Extend appointment_change with purpose = 'RECOVERY' and review/commit bindings.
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
    ADD COLUMN recovery_review_id uuid NULL,
    ADD COLUMN recovery_commit_id uuid NULL,
    ADD CONSTRAINT appointment_change_purpose_enum_v52 CHECK (purpose IN ('BOOKING', 'WAITLIST', 'RECOVERY')),
    ADD CONSTRAINT appointment_change_purpose_v52 CHECK (
        (purpose = 'BOOKING' AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL
            AND recovery_review_id IS NULL AND recovery_commit_id IS NULL)
        OR (purpose = 'WAITLIST' AND waitlist_entry_id IS NOT NULL AND waitlist_offer_id IS NOT NULL
            AND recovery_review_id IS NULL AND recovery_commit_id IS NULL)
        OR (purpose = 'RECOVERY' AND recovery_review_id IS NOT NULL AND recovery_commit_id IS NOT NULL
            AND waitlist_entry_id IS NULL AND waitlist_offer_id IS NULL)
    ),
    ADD FOREIGN KEY (tenant_id, recovery_review_id) REFERENCES recovery_review(tenant_id, id);

CREATE UNIQUE INDEX ux_appointment_change_recovery_commit
    ON appointment_change(tenant_id, appointment_id, recovery_commit_id)
    WHERE recovery_commit_id IS NOT NULL;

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
     OR NEW.recovery_commit_id IS DISTINCT FROM OLD.recovery_commit_id THEN
    RAISE EXCEPTION 'appointment_change immutable content cannot be modified' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END $$;

-- 4. Extend incident_receipt with RESOLVE_INCIDENT.
ALTER TABLE incident_receipt DROP CONSTRAINT incident_receipt_operation_type_check;
ALTER TABLE incident_receipt
    ADD CONSTRAINT incident_receipt_operation_type_v52 CHECK (
        operation_type IN ('REPORT_INCIDENT', 'RECOVER_RESOURCE', 'GENERATE_RECOVERY_PLANS', 'RESOLVE_INCIDENT')
    );

-- 5. Incident-scoped manual recovery cases and append-only action/audit ledger.
CREATE TABLE recovery_case (
    tenant_id                uuid         NOT NULL REFERENCES tenant(id),
    id                       uuid         NOT NULL,
    incident_id              uuid         NOT NULL,
    incident_fact_version    bigint       NOT NULL CHECK (incident_fact_version >= 1),
    group_id                 uuid         NOT NULL,
    generation               bigint       NOT NULL CHECK (generation >= 1),
    department_id            uuid         NOT NULL,
    task_id                  uuid         NULL,
    appointment_id           uuid         NULL,
    trigger_reason           varchar(64)  NOT NULL,
    source_job_id            uuid         NULL,
    source_plan_id           uuid         NULL,
    source_review_id         uuid         NULL,
    status                   varchar(24)  NOT NULL DEFAULT 'OPEN'
        CHECK (status IN ('OPEN', 'ASSIGNED', 'ACCEPTED', 'CLOSED')),
    assigned_to_principal_id uuid         NULL,
    accepted_by_principal_id uuid         NULL,
    accepted_at              timestamptz  NULL,
    closed_by_principal_id   uuid         NULL,
    closed_at                timestamptz  NULL,
    resolution_type          varchar(32)  NULL
        CHECK (resolution_type IS NULL OR resolution_type IN (
            'RECOVERY_COMMITTED', 'PATIENT_RESCHEDULED', 'PATIENT_CANCELLED',
            'TASK_COMPLETED', 'UNCHANGED_VERIFIED', 'MANUAL_COORDINATED'
        )),
    resolution_ref_id        uuid         NULL,
    resolution_note          varchar(500) NULL,
    version                  bigint       NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at               timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at               timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, incident_id) REFERENCES incident(tenant_id, id),
    FOREIGN KEY (tenant_id, group_id) REFERENCES incident_group(tenant_id, id),
    FOREIGN KEY (tenant_id, department_id) REFERENCES department(tenant_id, id),
    FOREIGN KEY (tenant_id, assigned_to_principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, accepted_by_principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, closed_by_principal_id) REFERENCES principal(tenant_id, id),
    CHECK (status <> 'ASSIGNED' OR assigned_to_principal_id IS NOT NULL),
    CHECK (status <> 'ACCEPTED' OR (assigned_to_principal_id IS NOT NULL AND accepted_by_principal_id IS NOT NULL AND accepted_at IS NOT NULL)),
    CHECK (status <> 'CLOSED' OR (closed_by_principal_id IS NOT NULL AND closed_at IS NOT NULL AND resolution_type IS NOT NULL))
);

CREATE UNIQUE INDEX ux_recovery_case_active
    ON recovery_case(tenant_id, incident_id, COALESCE(task_id, '00000000-0000-0000-0000-000000000000'::uuid))
    WHERE status <> 'CLOSED';

CREATE INDEX ix_recovery_case_list
    ON recovery_case(tenant_id, department_id, status, created_at DESC, id DESC);

CREATE TABLE recovery_case_action (
    tenant_id           uuid         NOT NULL REFERENCES tenant(id),
    principal_id        uuid         NOT NULL,
    case_id             uuid         NOT NULL,
    idempotency_key     varchar(128) NOT NULL,
    action              varchar(32)  NOT NULL
        CHECK (action IN ('ASSIGN', 'ACCEPT', 'NOTE', 'REQUEST_REPLAN', 'CLOSE')),
    request_digest      varchar(64)  NOT NULL,
    target_principal_id uuid         NULL,
    note                varchar(500) NULL,
    version_before      bigint       NOT NULL CHECK (version_before >= 1),
    version_after       bigint       NOT NULL CHECK (version_after >= 1),
    http_status         integer      NOT NULL,
    response_body       jsonb        NOT NULL,
    created_at          timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, principal_id, case_id, idempotency_key),
    FOREIGN KEY (tenant_id, principal_id) REFERENCES principal(tenant_id, id),
    FOREIGN KEY (tenant_id, case_id) REFERENCES recovery_case(tenant_id, id),
    FOREIGN KEY (tenant_id, target_principal_id) REFERENCES principal(tenant_id, id)
);
