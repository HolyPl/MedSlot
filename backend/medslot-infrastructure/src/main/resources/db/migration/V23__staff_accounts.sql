ALTER TABLE staff_member ADD COLUMN active boolean NOT NULL DEFAULT true;
ALTER TABLE principal ADD COLUMN staff_id uuid,
    ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    ADD CONSTRAINT principal_staff_fk FOREIGN KEY (tenant_id,staff_id) REFERENCES staff_member(tenant_id,id),
    ADD CONSTRAINT principal_staff_unique UNIQUE (tenant_id,staff_id);
CREATE TABLE principal_role (
    tenant_id uuid NOT NULL,
    principal_id uuid NOT NULL,
    role varchar(16) NOT NULL CHECK (role IN ('ADMIN','EXAM_STAFF')),
    PRIMARY KEY (tenant_id,principal_id,role),
    FOREIGN KEY (tenant_id,principal_id) REFERENCES principal(tenant_id,id)
);
INSERT INTO principal_role(tenant_id,principal_id,role) SELECT tenant_id,id,role FROM principal;
ALTER TABLE principal DROP COLUMN role;
-- Explicit upgrade policy: all existing sessions must log in again.
UPDATE auth_session SET revoked_at=clock_timestamp() WHERE revoked_at IS NULL;
