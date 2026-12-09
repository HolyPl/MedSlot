CREATE TABLE tenant (
 id uuid PRIMARY KEY, tenant_key varchar(64) NOT NULL UNIQUE CHECK (tenant_key ~ '^[a-z][a-z0-9-]{2,63}$'),
 name varchar(120) NOT NULL CHECK(length(trim(name))>0), active boolean NOT NULL DEFAULT true
);
CREATE TABLE principal (
 id uuid PRIMARY KEY, tenant_id uuid NOT NULL REFERENCES tenant(id), username varchar(64) NOT NULL,
 password_hash varchar(100) NOT NULL, role varchar(16) NOT NULL CHECK(role='ADMIN'), active boolean NOT NULL DEFAULT true,
 UNIQUE(tenant_id,username), UNIQUE(tenant_id,id)
);
CREATE TABLE auth_session (
 token_hash char(64) PRIMARY KEY, tenant_id uuid NOT NULL, principal_id uuid NOT NULL,
 expires_at timestamptz NOT NULL, revoked_at timestamptz,
 FOREIGN KEY(tenant_id,principal_id) REFERENCES principal(tenant_id,id)
);
CREATE INDEX auth_session_expiry ON auth_session(expires_at);

