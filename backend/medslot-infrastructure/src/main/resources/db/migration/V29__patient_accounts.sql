ALTER TABLE principal ADD COLUMN patient_id uuid;
ALTER TABLE principal
    ADD CONSTRAINT principal_patient_fk FOREIGN KEY (tenant_id, patient_id) REFERENCES patient(tenant_id, id),
    ADD CONSTRAINT principal_patient_unique UNIQUE (tenant_id, patient_id),
    ADD CONSTRAINT principal_identity_exclusive CHECK (num_nonnulls(staff_id, patient_id) <= 1);

ALTER TABLE principal_role DROP CONSTRAINT principal_role_role_check;
ALTER TABLE principal_role
    ADD CONSTRAINT principal_role_role_check CHECK (role IN ('ADMIN', 'EXAM_STAFF', 'PATIENT'));
