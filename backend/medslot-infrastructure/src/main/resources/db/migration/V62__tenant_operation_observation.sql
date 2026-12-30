-- D-M10-02: lossy, minimal 24h operational samples; never business authority.
CREATE TABLE operation_observation (
 id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
 tenant_id uuid NOT NULL REFERENCES tenant(id),
 observed_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(observed_at)),
 trace_id uuid NOT NULL,correlation_id uuid NOT NULL,span_id uuid NOT NULL,cause_id uuid,
 operation text NOT NULL CHECK(operation IN ('HTTP','SEARCH','SOLVE','VERIFY','BOOKING','OUTBOX','MQ','INBOX','NOTICE','AGENT','TOOL')),
 stage text NOT NULL CHECK(stage IN ('START','FINISH','FILTER','SOLVE','VERIFY','COMMIT','PUBLISH','RECEIVE','RESULT')),
 outcome text NOT NULL CHECK(outcome IN ('OK','COMMITTED','REPLAY','REJECTED','FAILED','UNKNOWN','DEDUPLICATED','DEGRADED')),
 reason_code text NOT NULL CHECK(reason_code IN ('NONE','CONFLICT','BUSY','UNAVAILABLE','LEGACY','DENIED','INVALID','BUSINESS','UNKNOWN')),
 elapsed_us bigint NOT NULL CHECK(elapsed_us>=0),candidate_count integer CHECK(candidate_count IS NULL OR candidate_count>=0)
);
CREATE INDEX operation_observation_tenant_time ON operation_observation(tenant_id,observed_at DESC,id DESC);
CREATE INDEX operation_observation_trace ON operation_observation(tenant_id,trace_id,observed_at DESC,id DESC);
CREATE INDEX operation_observation_expiry ON operation_observation(observed_at,id);
ALTER TABLE outbox_event ADD COLUMN trace_id uuid,ADD COLUMN correlation_id uuid,ADD COLUMN trace_parent_id uuid;
ALTER TABLE outbox_event ADD CONSTRAINT outbox_trace_complete CHECK
 ((trace_id IS NULL AND correlation_id IS NULL AND trace_parent_id IS NULL) OR
  (trace_id IS NOT NULL AND correlation_id IS NOT NULL AND trace_parent_id IS NOT NULL));
