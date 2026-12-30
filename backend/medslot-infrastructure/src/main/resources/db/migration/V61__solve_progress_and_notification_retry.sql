-- D-M09-02. No change to V60 or to the authoritative solve/booking protocols.
ALTER TABLE exam_order ADD CONSTRAINT exam_order_patient_reference UNIQUE(tenant_id,id,patient_id);
CREATE TABLE solve_progress (
 tenant_id uuid NOT NULL REFERENCES tenant(id),
 kind text NOT NULL CHECK(kind IN ('BOOKING','RECOVERY')),
 stream_id uuid NOT NULL,
 subject_id uuid NOT NULL,
 patient_id uuid,
 state text NOT NULL CHECK(state IN ('SOLVING','VERIFYING','PLANS_READY','NO_MATCH','UNKNOWN','FAILED','INTERRUPTED','QUEUED','RUNNING','READY','PARTIAL','MANUAL_REQUIRED','STALE','SUPERSEDED')),
 head_seq bigint NOT NULL CHECK(head_seq>0),
 deadline_at timestamptz CHECK(deadline_at IS NULL OR isfinite(deadline_at)),
 updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,kind,stream_id),
 FOREIGN KEY(tenant_id,patient_id) REFERENCES patient(tenant_id,id),
 FOREIGN KEY(tenant_id,subject_id,patient_id) REFERENCES exam_order(tenant_id,id,patient_id),
 CHECK((kind='BOOKING' AND patient_id IS NOT NULL AND deadline_at IS NOT NULL)
    OR (kind='RECOVERY' AND patient_id IS NULL AND deadline_at IS NULL))
);
CREATE INDEX solve_progress_interrupted ON solve_progress(deadline_at,stream_id)
 WHERE kind='BOOKING' AND state IN ('SOLVING','VERIFYING');
CREATE TABLE solve_progress_event (
 tenant_id uuid NOT NULL,
 kind text NOT NULL,
 stream_id uuid NOT NULL,
 seq bigint NOT NULL CHECK(seq>0),
 phase text NOT NULL CHECK(phase IN ('SOLVING','VERIFYING','PLANS_READY','NO_MATCH','UNKNOWN','FAILED','INTERRUPTED','QUEUED','RUNNING','READY','PARTIAL','MANUAL_REQUIRED','STALE','SUPERSEDED')),
 safe_code text NOT NULL CHECK(safe_code IN ('STATE_COMMITTED','TAKEOVER','BASELINE','REQUERY_REQUIRED')),
 occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,kind,stream_id,seq),
 FOREIGN KEY(tenant_id,kind,stream_id) REFERENCES solve_progress(tenant_id,kind,stream_id)
);
CREATE FUNCTION solve_progress_event_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'progress events cannot be updated' USING ERRCODE='23514'; END $$;
CREATE TRIGGER solve_progress_event_immutable BEFORE UPDATE ON solve_progress_event
 FOR EACH ROW EXECUTE FUNCTION solve_progress_event_immutable();

CREATE FUNCTION advance_solve_progress(t uuid,k text,s uuid,next_state text,code text) RETURNS bigint LANGUAGE plpgsql AS $$
DECLARE old_state text; n bigint;
BEGIN
 SELECT state INTO old_state FROM solve_progress WHERE tenant_id=t AND kind=k AND stream_id=s FOR UPDATE;
 IF NOT FOUND THEN RAISE EXCEPTION 'progress missing' USING ERRCODE='23514'; END IF;
 IF old_state=next_state AND code<>'TAKEOVER' THEN RETURN NULL; END IF;
 IF old_state NOT IN ('SOLVING','VERIFYING','QUEUED','RUNNING') AND next_state IN ('SOLVING','VERIFYING','QUEUED','RUNNING') THEN
   RAISE EXCEPTION 'terminal progress cannot resume' USING ERRCODE='23514';
 END IF;
 UPDATE solve_progress SET state=next_state,head_seq=head_seq+1,updated_at=clock_timestamp()
 WHERE tenant_id=t AND kind=k AND stream_id=s RETURNING head_seq INTO n;
 INSERT INTO solve_progress_event(tenant_id,kind,stream_id,seq,phase,safe_code) VALUES(t,k,s,n,next_state,code);
 RETURN n;
END $$;

-- Migration holds table locks; existing jobs get a single truthful baseline, never invented history.
LOCK TABLE recovery_solve_job IN SHARE ROW EXCLUSIVE MODE;
INSERT INTO solve_progress(tenant_id,kind,stream_id,subject_id,state,head_seq)
 SELECT tenant_id,'RECOVERY',id,group_id,state,1 FROM recovery_solve_job;
INSERT INTO solve_progress_event(tenant_id,kind,stream_id,seq,phase,safe_code)
 SELECT tenant_id,'RECOVERY',id,1,state,'BASELINE' FROM recovery_solve_job;
CREATE FUNCTION track_recovery_solve_progress() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='INSERT' THEN
   INSERT INTO solve_progress(tenant_id,kind,stream_id,subject_id,state,head_seq) VALUES(NEW.tenant_id,'RECOVERY',NEW.id,NEW.group_id,NEW.state,1);
   INSERT INTO solve_progress_event(tenant_id,kind,stream_id,seq,phase,safe_code) VALUES(NEW.tenant_id,'RECOVERY',NEW.id,1,NEW.state,'STATE_COMMITTED');
 ELSIF NEW.state IS DISTINCT FROM OLD.state OR (NEW.state='RUNNING' AND NEW.fence IS DISTINCT FROM OLD.fence) THEN
   PERFORM advance_solve_progress(NEW.tenant_id,'RECOVERY',NEW.id,NEW.state,
     CASE WHEN NEW.state=OLD.state THEN 'TAKEOVER' ELSE 'STATE_COMMITTED' END);
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER track_recovery_solve_progress AFTER INSERT OR UPDATE ON recovery_solve_job
 FOR EACH ROW EXECUTE FUNCTION track_recovery_solve_progress();

ALTER TABLE notification_job ADD COLUMN job_ref uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE notification_job ADD CONSTRAINT notification_job_ref UNIQUE(job_ref);
ALTER TABLE notification_job ADD CONSTRAINT notification_tenant_job_ref UNIQUE(tenant_id,job_ref);
CREATE INDEX notification_job_admin_page ON notification_job(tenant_id,state,due_at,job_ref);
CREATE TABLE notification_retry_receipt (
 tenant_id uuid NOT NULL,
 job_ref uuid NOT NULL,
 actor_principal_id uuid NOT NULL,
 command_id uuid NOT NULL,
 request_digest text NOT NULL CHECK(request_digest ~ '^[0-9a-f]{64}$'),
 old_fence bigint NOT NULL CHECK(old_fence>=0),
 new_fence bigint NOT NULL CHECK(new_fence>old_fence),
 old_reason text NOT NULL CHECK(old_reason IN ('TRANSIENT_FAILURE','ATTEMPTS_EXHAUSTED')),
 old_attempts integer NOT NULL CHECK(old_attempts BETWEEN 0 AND 3),
 decision text NOT NULL CHECK(decision='REQUEUED'),
 decided_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,actor_principal_id,command_id),
 UNIQUE(tenant_id,job_ref),
 FOREIGN KEY(tenant_id,job_ref) REFERENCES notification_job(tenant_id,job_ref),
 FOREIGN KEY(tenant_id,actor_principal_id) REFERENCES principal(tenant_id,id)
);
CREATE FUNCTION notification_retry_receipt_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'retry receipt is immutable' USING ERRCODE='23514'; END $$;
CREATE TRIGGER notification_retry_receipt_immutable BEFORE UPDATE OR DELETE ON notification_retry_receipt
 FOR EACH ROW EXECUTE FUNCTION notification_retry_receipt_immutable();
