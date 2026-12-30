-- D-M08-05 r1 (§4.2): Forward-only migration on top of V56.
-- Binds each patient read-only negotiation run to its originating login session_ref (V55)
-- without copying secret token_hash or creating a foreign key that could block logout/cleanup.

ALTER TABLE agent_run
    ADD COLUMN origin_auth_session_ref uuid NULL;

CREATE INDEX idx_agent_run_origin_session
    ON agent_run(tenant_id, principal_id, origin_auth_session_ref)
    WHERE origin_auth_session_ref IS NOT NULL;

CREATE OR REPLACE FUNCTION protect_agent_run_origin_session_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.origin_auth_session_ref IS NOT NULL
       AND NEW.origin_auth_session_ref IS DISTINCT FROM OLD.origin_auth_session_ref
    THEN
        RAISE EXCEPTION 'agent_run.origin_auth_session_ref is immutable once bound' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER trg_agent_run_origin_session_immutable
    BEFORE UPDATE ON agent_run
    FOR EACH ROW
    EXECUTE FUNCTION protect_agent_run_origin_session_immutable();
