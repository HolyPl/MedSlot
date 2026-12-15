CREATE TABLE auth_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id uuid,
    tenant_key varchar(64) NOT NULL,
    principal_id uuid,
    actor_id uuid,
    event_type varchar(40) NOT NULL,
    outcome varchar(16) NOT NULL CHECK (outcome IN ('SUCCESS', 'FAILURE', 'DENIED')),
    detail varchar(200),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX auth_event_tenant_created_idx ON auth_event(tenant_id, created_at DESC, id DESC);
