CREATE TABLE durable_timer (
    tenant_id text NOT NULL CHECK (btrim(tenant_id)<>''),
    timer_key text NOT NULL CHECK (btrim(timer_key)<>''),
    due_at timestamptz NOT NULL CHECK (isfinite(due_at)),
    event_id text NOT NULL UNIQUE CHECK (btrim(event_id)<>''),
    envelope jsonb NOT NULL CHECK (jsonb_typeof(envelope)='object'),
    state text NOT NULL DEFAULT 'WAITING' CHECK (state IN ('WAITING','FIRED','CANCELLED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    fired_at timestamptz,
    cancelled_at timestamptz,
    PRIMARY KEY (tenant_id,timer_key),
    CHECK (envelope ?& ARRAY['eventId','tenantId']),
    CHECK (jsonb_typeof(envelope->'eventId')='string'),
    CHECK (jsonb_typeof(envelope->'tenantId')='string'),
    CHECK (envelope->>'eventId'=event_id),
    CHECK (envelope->>'tenantId'=tenant_id),
    CHECK ((state='FIRED')=(fired_at IS NOT NULL)),
    CHECK ((state='CANCELLED')=(cancelled_at IS NOT NULL))
);
CREATE INDEX durable_timer_due ON durable_timer(due_at,created_at,tenant_id,timer_key) WHERE state='WAITING';
COMMENT ON TABLE durable_timer IS 'One-shot durable trigger; FIRED means corresponding Outbox insert committed, not target business completion';
