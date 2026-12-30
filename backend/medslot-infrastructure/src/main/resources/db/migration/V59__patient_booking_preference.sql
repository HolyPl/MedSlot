-- D-M08-07 r1 §3.1: Single non-clinical patient booking time-of-day preference (ADR-008 #time-preference).
-- One row per (tenant_id, patient_id). ACTIVE requires explicit value + consent timestamp + consenting principal.
-- REVOKED / DELETED immediately clears value and removable consent metadata while preserving version tombstone
-- to prevent stale PUT resurrection. No default rows, no backfill, no free text, no history table.
CREATE TABLE patient_booking_preference (
    tenant_id uuid NOT NULL,
    patient_id uuid NOT NULL,
    value varchar(16) NULL CHECK (value IS NULL OR value IN ('MORNING', 'AFTERNOON')),
    state varchar(16) NOT NULL CHECK (state IN ('ACTIVE', 'REVOKED', 'DELETED')),
    version bigint NOT NULL CHECK (version > 0),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    consented_at timestamptz NULL,
    consent_principal_id uuid NULL,
    PRIMARY KEY (tenant_id, patient_id),
    FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
    FOREIGN KEY (tenant_id, consent_principal_id) REFERENCES principal(tenant_id, id),
    CHECK (
        (state = 'ACTIVE' AND value IS NOT NULL AND consented_at IS NOT NULL AND consent_principal_id IS NOT NULL)
        OR (state IN ('REVOKED', 'DELETED') AND value IS NULL AND consented_at IS NULL AND consent_principal_id IS NULL)
    )
);
