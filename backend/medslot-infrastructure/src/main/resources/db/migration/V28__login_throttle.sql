CREATE TABLE login_throttle (
    tenant_key varchar(64) NOT NULL,
    username varchar(64) NOT NULL,
    failure_count integer NOT NULL CHECK (failure_count > 0),
    window_started_at timestamptz NOT NULL,
    blocked_until timestamptz,
    updated_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_key, username)
);
CREATE INDEX login_throttle_updated_idx ON login_throttle(updated_at);
