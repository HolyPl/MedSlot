-- D-M07-01 r1: Incident immediate blocking, multi-incident coordination groups, impact ledger, and recovery work.
-- Forward-only migration on top of V48. Preserves all historical V36 maintenance/safety rows untouched.

ALTER TABLE principal_role DROP CONSTRAINT principal_role_role_check;
ALTER TABLE principal_role
    ADD CONSTRAINT principal_role_role_check CHECK (role IN ('ADMIN', 'EXAM_STAFF', 'OPERATOR', 'PATIENT'));

CREATE TABLE incident_group (
    tenant_id              uuid         NOT NULL REFERENCES tenant(id),
    id                     uuid         NOT NULL,
    status                 varchar(32)  NOT NULL DEFAULT 'OPEN'
        CHECK (status IN ('OPEN', 'ANALYZING', 'INPUT_READY', 'TRUNCATED', 'INCOMPLETE', 'NEEDS_REVIEW', 'SUPERSEDED')),
    generation             bigint       NOT NULL DEFAULT 1 CHECK (generation >= 1),
    superseded_by_group_id uuid         NULL,
    input_digest           varchar(64)  NULL,
    input_snapshot         jsonb        NULL,
    status_reason          varchar(500) NULL,
    created_at             timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at             timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, superseded_by_group_id) REFERENCES incident_group(tenant_id, id),
    CHECK (superseded_by_group_id IS NULL OR superseded_by_group_id <> id),
    CHECK (status <> 'SUPERSEDED' OR superseded_by_group_id IS NOT NULL)
);

CREATE INDEX ix_incident_group_active ON incident_group(tenant_id, status, updated_at DESC);

CREATE TABLE incident (
    tenant_id                uuid         NOT NULL REFERENCES tenant(id),
    id                       uuid         NOT NULL,
    department_id            uuid         NOT NULL,
    kind                     varchar(32)  NOT NULL
        CHECK (kind IN ('EQUIPMENT_FAILURE', 'STAFF_UNAVAILABLE', 'EXAM_OVERRUN')),
    status                   varchar(32)  NOT NULL DEFAULT 'OPEN'
        CHECK (status IN ('OPEN', 'RECOVERY_PENDING', 'RESOURCE_RECOVERED', 'RESOLVED')),
    resource_kind            varchar(24)  NULL
        CHECK (resource_kind IS NULL OR resource_kind IN ('EQUIPMENT', 'STAFF', 'ROOM')),
    resource_id              uuid         NULL,
    source_task_id           uuid         NULL,
    fact_version             bigint       NOT NULL DEFAULT 1 CHECK (fact_version >= 1),
    group_id                 uuid         NOT NULL,
    effective_from           timestamptz  NOT NULL,
    effective_to             timestamptz  NULL,
    reason                   varchar(500) NOT NULL,
    reported_by_principal_id uuid         NULL,
    reported_source          varchar(32)  NOT NULL DEFAULT 'MANUAL'
        CHECK (reported_source IN ('MANUAL', 'AUTO_DELAY')),
    reported_at              timestamptz  NOT NULL DEFAULT clock_timestamp(),
    updated_at               timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, department_id) REFERENCES department(tenant_id, id),
    FOREIGN KEY (tenant_id, group_id) REFERENCES incident_group(tenant_id, id),
    CHECK (effective_to IS NULL OR effective_to > effective_from),
    CHECK (
        (kind IN ('EQUIPMENT_FAILURE', 'STAFF_UNAVAILABLE') AND resource_kind IS NOT NULL AND resource_id IS NOT NULL)
        OR (kind = 'EXAM_OVERRUN' AND source_task_id IS NOT NULL)
    )
);

CREATE UNIQUE INDEX ux_incident_active_resource
    ON incident(tenant_id, kind, resource_kind, resource_id)
    WHERE status IN ('OPEN', 'RECOVERY_PENDING') AND resource_id IS NOT NULL;

CREATE UNIQUE INDEX ux_incident_active_overrun
    ON incident(tenant_id, kind, source_task_id)
    WHERE status IN ('OPEN', 'RECOVERY_PENDING') AND source_task_id IS NOT NULL;

CREATE INDEX ix_incident_dept_list
    ON incident(tenant_id, department_id, reported_at DESC, id DESC);

CREATE INDEX ix_incident_group
    ON incident(tenant_id, group_id);

CREATE INDEX ix_incident_active_block_lookup
    ON incident(tenant_id, resource_kind, resource_id)
    WHERE status IN ('OPEN', 'RECOVERY_PENDING') AND resource_id IS NOT NULL;

CREATE TABLE incident_event_log (
    tenant_id          uuid         NOT NULL REFERENCES tenant(id),
    id                 uuid         NOT NULL,
    incident_id        uuid         NOT NULL,
    event_kind         varchar(32)  NOT NULL
        CHECK (event_kind IN ('REPORTED', 'MERGED_REPORT', 'RECOVERY_PENDING', 'RESOURCE_RECOVERED', 'GROUP_MERGED')),
    actor_principal_id uuid         NULL,
    reason             varchar(500) NOT NULL,
    metadata           jsonb        NOT NULL DEFAULT '{}'::jsonb,
    created_at         timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, id),
    FOREIGN KEY (tenant_id, incident_id) REFERENCES incident(tenant_id, id)
);

CREATE INDEX ix_incident_event_log_inc ON incident_event_log(tenant_id, incident_id, created_at ASC);

CREATE TABLE incident_impact (
    tenant_id      uuid        NOT NULL REFERENCES tenant(id),
    group_id       uuid        NOT NULL,
    generation     bigint      NOT NULL CHECK (generation >= 1),
    task_id        uuid        NOT NULL,
    appointment_id uuid        NOT NULL,
    department_id  uuid        NOT NULL,
    patient_id     uuid        NOT NULL,
    impact_class   varchar(24) NOT NULL
        CHECK (impact_class IN ('DIRECT', 'DEPENDENCY', 'POTENTIAL_BLOCKER')),
    hop_depth      integer     NOT NULL DEFAULT 0 CHECK (hop_depth >= 0),
    earliest_start timestamptz NULL,
    latest_start   timestamptz NULL,
    reasons        jsonb       NOT NULL DEFAULT '[]'::jsonb,
    created_at     timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, group_id, generation, task_id),
    FOREIGN KEY (tenant_id, group_id) REFERENCES incident_group(tenant_id, id)
);

CREATE INDEX ix_incident_impact_detail_page
    ON incident_impact(tenant_id, group_id, generation, impact_class, task_id);

CREATE INDEX ix_incident_impact_appt_reverse
    ON incident_impact(tenant_id, appointment_id, group_id, generation);

CREATE TABLE recovery_work (
    tenant_id         uuid         NOT NULL REFERENCES tenant(id),
    group_id          uuid         NOT NULL,
    target_generation bigint       NOT NULL CHECK (target_generation >= 1),
    state             varchar(24)  NOT NULL DEFAULT 'READY'
        CHECK (state IN ('READY', 'RUNNING', 'COMPLETED', 'FAILED', 'SUPERSEDED')),
    lease_until       timestamptz  NULL,
    fence             bigint       NOT NULL DEFAULT 0 CHECK (fence >= 0),
    attempt_count     integer      NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at   timestamptz  NOT NULL DEFAULT clock_timestamp(),
    cursor_task_id    uuid         NULL,
    pages_written     integer      NOT NULL DEFAULT 0 CHECK (pages_written >= 0),
    last_error        varchar(500) NULL,
    updated_at        timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, group_id),
    FOREIGN KEY (tenant_id, group_id) REFERENCES incident_group(tenant_id, id)
);

CREATE INDEX ix_recovery_work_claim
    ON recovery_work(state, next_attempt_at, lease_until)
    WHERE state IN ('READY', 'RUNNING');

CREATE TABLE incident_receipt (
    tenant_id       uuid        NOT NULL REFERENCES tenant(id),
    operation_type  varchar(32) NOT NULL
        CHECK (operation_type IN ('REPORT_INCIDENT', 'RECOVER_RESOURCE')),
    idempotency_key uuid        NOT NULL,
    payload_hash    varchar(64) NOT NULL,
    http_status     integer     NOT NULL,
    response_body   jsonb       NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, operation_type, idempotency_key)
);
