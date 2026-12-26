-- D-M08-03 r2 (§9.6 & §10): Forward-only migration on top of V54.
-- 1. Adds a non-secret random UUID session_ref to auth_session so booking authorizations bind to the
--    exact issuing login session without copying token_hash or blocking session cleanup.
-- 2. Adds immutable auth_session_ref, auth_session_expires_at, expected_hold_version, and bounded
--    business_attempts (0..3) to agent_booking_action.

ALTER TABLE auth_session
    ADD COLUMN session_ref uuid NOT NULL DEFAULT gen_random_uuid();

CREATE UNIQUE INDEX ux_auth_session_ref
    ON auth_session(tenant_id, principal_id, session_ref);

ALTER TABLE agent_booking_action
    ADD COLUMN auth_session_ref uuid NULL,
    ADD COLUMN auth_session_expires_at timestamptz NULL,
    ADD COLUMN expected_hold_version bigint NULL CHECK (expected_hold_version IS NULL OR expected_hold_version >= 1),
    ADD COLUMN business_attempts integer NOT NULL DEFAULT 0 CHECK (business_attempts >= 0 AND business_attempts <= 3);

CREATE OR REPLACE FUNCTION protect_agent_booking_action_bindings() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'agent_booking_action rows cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF NEW.stage_version IS DISTINCT FROM OLD.stage_version
       OR NEW.source_run_id IS DISTINCT FROM OLD.source_run_id
       OR NEW.principal_id IS DISTINCT FROM OLD.principal_id
       OR NEW.patient_id IS DISTINCT FROM OLD.patient_id
       OR NEW.order_id IS DISTINCT FROM OLD.order_id
       OR NEW.order_revision IS DISTINCT FROM OLD.order_revision
       OR NEW.action_type IS DISTINCT FROM OLD.action_type
       OR NEW.command_id IS DISTINCT FROM OLD.command_id
       OR NEW.request_digest IS DISTINCT FROM OLD.request_digest
       OR NEW.plan_id IS DISTINCT FROM OLD.plan_id
       OR NEW.hold_id IS DISTINCT FROM OLD.hold_id
       OR NEW.binding_digest IS DISTINCT FROM OLD.binding_digest
       OR NEW.view_digest IS DISTINCT FROM OLD.view_digest
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
       OR NEW.operation_key IS DISTINCT FROM OLD.operation_key
       OR NEW.booking_key IS DISTINCT FROM OLD.booking_key
       OR NEW.auth_session_ref IS DISTINCT FROM OLD.auth_session_ref
       OR NEW.auth_session_expires_at IS DISTINCT FROM OLD.auth_session_expires_at
       OR NEW.expected_hold_version IS DISTINCT FROM OLD.expected_hold_version
    THEN
        RAISE EXCEPTION 'agent_booking_action binding fields are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.business_attempts < OLD.business_attempts THEN
        RAISE EXCEPTION 'agent_booking_action.business_attempts cannot decrease' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
