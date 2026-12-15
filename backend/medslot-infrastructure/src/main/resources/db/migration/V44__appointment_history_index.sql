-- D-M04-01B (§5): Composite keyset pagination index for PATIENT-self appointment history
-- ordered by (confirmed_at DESC, id DESC) scoped to (tenant_id, patient_id).
CREATE INDEX appointment_patient_history
    ON appointment(tenant_id, patient_id, confirmed_at DESC, id DESC);
