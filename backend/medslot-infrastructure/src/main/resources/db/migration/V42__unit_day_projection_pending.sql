-- D-M03-03 r1: Dedicated pending rebuild table for UNIT-day Redis Bitmap projection.
-- Stores ONLY unfinished projection rebuild targets (never inventory, quota, or booking authority).

CREATE TABLE unit_day_projection_pending (
    tenant_id uuid NOT NULL,
    unit_id uuid NOT NULL,
    utc_day date NOT NULL,
    target_version bigint NOT NULL CHECK (target_version > 0),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz NOT NULL DEFAULT now() CHECK (isfinite(next_attempt_at)),
    last_error_code varchar(64),
    updated_at timestamptz NOT NULL DEFAULT now() CHECK (isfinite(updated_at)),
    PRIMARY KEY (tenant_id, unit_id, utc_day),
    FOREIGN KEY (tenant_id, unit_id) REFERENCES resource_capacity_unit(tenant_id, id)
);

CREATE INDEX idx_unit_day_projection_pending_due
    ON unit_day_projection_pending (next_attempt_at, tenant_id, unit_id, utc_day)
    WHERE attempts < 5;
