ALTER TABLE outbox_event DROP CONSTRAINT outbox_event_delivery_state_check;
ALTER TABLE outbox_event
    ADD COLUMN delivery_token bigint NOT NULL DEFAULT 0 CHECK (delivery_token >= 0),
    ADD COLUMN attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    ADD COLUMN lease_until timestamptz,
    ADD COLUMN next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ADD COLUMN published_at timestamptz,
    ADD COLUMN last_error_code text,
    ADD CONSTRAINT outbox_delivery_states CHECK (delivery_state IN ('PENDING','IN_FLIGHT','PUBLISHED','FAILED')),
    ADD CONSTRAINT outbox_lease_state CHECK ((delivery_state='IN_FLIGHT') = (lease_until IS NOT NULL)),
    ADD CONSTRAINT outbox_published_state CHECK ((delivery_state='PUBLISHED') = (published_at IS NOT NULL));
DROP INDEX outbox_pending;
CREATE INDEX outbox_due ON outbox_event(next_attempt_at,created_at,event_id) WHERE delivery_state='PENDING';
CREATE INDEX outbox_expired_lease ON outbox_event(lease_until,created_at,event_id) WHERE delivery_state='IN_FLIGHT';
