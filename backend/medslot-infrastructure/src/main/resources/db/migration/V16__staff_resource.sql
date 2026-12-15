-- A resource is the stable scheduling identity of a staff member, independent of login and qualifications.
CREATE TABLE staff_resource (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL,
    staff_id uuid NOT NULL,
    kind varchar(16) NOT NULL CHECK (kind IN ('DOCTOR', 'TECHNICIAN')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, staff_id),
    FOREIGN KEY (tenant_id, staff_id) REFERENCES staff_member(tenant_id, id) ON DELETE RESTRICT
);
