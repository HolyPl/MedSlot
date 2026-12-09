CREATE TABLE outbox_event (
    event_id text PRIMARY KEY CHECK (btrim(event_id) <> ''),
    tenant_id text NOT NULL CHECK (btrim(tenant_id) <> ''),
    envelope jsonb NOT NULL,
    delivery_state text NOT NULL DEFAULT 'PENDING' CHECK (delivery_state = 'PENDING'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (jsonb_typeof(envelope) = 'object'),
    CHECK (envelope ?& ARRAY['eventId','tenantId']),
    CHECK (jsonb_typeof(envelope->'eventId') = 'string'),
    CHECK (jsonb_typeof(envelope->'tenantId') = 'string'),
    CHECK (envelope->>'eventId' = event_id),
    CHECK (envelope->>'tenantId' = tenant_id)
);
CREATE INDEX outbox_pending ON outbox_event(created_at, event_id) WHERE delivery_state = 'PENDING';
COMMENT ON TABLE outbox_event IS 'C1-S02 append-only fact; delivery lifecycle expanded in later migration, no publisher yet';
