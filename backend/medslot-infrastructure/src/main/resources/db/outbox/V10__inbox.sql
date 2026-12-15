CREATE TABLE inbox_event (
    tenant_id text NOT NULL CHECK (btrim(tenant_id)<>''),
    consumer_id text NOT NULL CHECK (btrim(consumer_id)<>''),
    event_id text NOT NULL CHECK (btrim(event_id)<>''),
    envelope jsonb NOT NULL CHECK (jsonb_typeof(envelope)='object'),
    processed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,consumer_id,event_id),
    CHECK (envelope ?& ARRAY['eventId','tenantId']),
    CHECK (jsonb_typeof(envelope->'eventId')='string'),
    CHECK (jsonb_typeof(envelope->'tenantId')='string'),
    CHECK (envelope->>'eventId'=event_id),
    CHECK (envelope->>'tenantId'=tenant_id)
);
CREATE TABLE inbox_delivery_failure (
    tenant_id text NOT NULL,
    consumer_id text NOT NULL,
    message_key text NOT NULL,
    body_digest text NOT NULL CHECK (body_digest ~ '^[0-9a-f]{64}$'),
    reason text NOT NULL,
    failure_count integer NOT NULL CHECK (failure_count>0),
    last_failed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,consumer_id,message_key,body_digest)
);
COMMENT ON TABLE inbox_event IS 'Committed only with protected local SQL effect; not an operation receipt for external effects';
COMMENT ON TABLE inbox_delivery_failure IS 'Post-rollback diagnostic and bounded retry ledger; no raw message or credentials';
