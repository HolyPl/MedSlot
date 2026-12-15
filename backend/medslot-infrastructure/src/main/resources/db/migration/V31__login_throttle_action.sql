ALTER TABLE login_throttle ADD COLUMN action varchar(16) NOT NULL DEFAULT 'LOGIN';
ALTER TABLE login_throttle DROP CONSTRAINT login_throttle_pkey;
ALTER TABLE login_throttle ADD CONSTRAINT login_throttle_pkey PRIMARY KEY (tenant_key, username, action);
ALTER TABLE login_throttle ADD CONSTRAINT login_throttle_action_check
    CHECK (action IN ('LOGIN', 'PATIENT_PASSWORD'));
