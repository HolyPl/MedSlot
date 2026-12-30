-- D-M09-01: only new UUID business events are registered; no historical backfill.
CREATE TABLE notification_job (
 tenant_id uuid NOT NULL REFERENCES tenant(id),
 event_id text NOT NULL REFERENCES outbox_event(event_id),
 kind text NOT NULL CHECK (kind IN ('AppointmentConfirmed','AppointmentCancelled','AppointmentRescheduled','WaitlistOfferCreated','WaitlistOfferTerminal','DelayImpactDetected')),
 state text NOT NULL DEFAULT 'READY' CHECK (state IN ('READY','RUNNING','RETRY','DONE','SUPPRESSED','DEAD')),
 due_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
 fence bigint NOT NULL DEFAULT 0 CHECK (fence>=0),
 owner text,
 lease_until timestamptz,
 reason_code text,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(tenant_id,event_id),
 CHECK ((state='RUNNING')=(owner IS NOT NULL AND lease_until IS NOT NULL)),
 CHECK (state='RUNNING' OR (owner IS NULL AND lease_until IS NULL)),
 CHECK (isfinite(due_at) AND isfinite(created_at) AND (lease_until IS NULL OR isfinite(lease_until)))
);
CREATE INDEX notification_job_due ON notification_job(due_at,event_id) WHERE state IN ('READY','RETRY');
CREATE INDEX notification_job_expired ON notification_job(lease_until,event_id) WHERE state='RUNNING';

CREATE TABLE patient_notification (
 tenant_id uuid NOT NULL,
 id uuid NOT NULL,
 patient_id uuid NOT NULL,
 topic_type text NOT NULL CHECK (topic_type IN ('APPOINTMENT','OFFER','DELAY')),
 topic_id uuid NOT NULL,
 topic_seq bigint NOT NULL CHECK (topic_seq>0),
 event_id text NOT NULL,
 fact_key text NOT NULL CHECK (btrim(fact_key)<>''),
 object_version bigint NOT NULL CHECK (object_version>0),
 kind text NOT NULL,
 change_id uuid,
 correction_of uuid,
 display jsonb NOT NULL CHECK (jsonb_typeof(display)='object'),
 delivered_at timestamptz NOT NULL DEFAULT clock_timestamp() CHECK (isfinite(delivered_at)),
 read_at timestamptz CHECK (read_at IS NULL OR isfinite(read_at)),
 PRIMARY KEY(tenant_id,id),
 FOREIGN KEY(tenant_id,patient_id) REFERENCES patient(tenant_id,id),
 FOREIGN KEY(tenant_id,event_id) REFERENCES notification_job(tenant_id,event_id),
 UNIQUE(tenant_id,event_id),
 UNIQUE(tenant_id,patient_id,topic_type,topic_id,fact_key),
 UNIQUE(tenant_id,patient_id,topic_type,topic_id,topic_seq),
 UNIQUE(tenant_id,patient_id,topic_type,topic_id,id),
 FOREIGN KEY(tenant_id,patient_id,topic_type,topic_id,correction_of)
   REFERENCES patient_notification(tenant_id,patient_id,topic_type,topic_id,id)
);
CREATE INDEX patient_notification_history ON patient_notification(tenant_id,patient_id,delivered_at DESC,id DESC);
CREATE INDEX patient_notification_unread ON patient_notification(tenant_id,patient_id,delivered_at DESC,id DESC) WHERE read_at IS NULL;

CREATE FUNCTION patient_notification_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' THEN RAISE EXCEPTION 'notification history is immutable' USING ERRCODE='23514'; END IF;
 IF (to_jsonb(NEW)-'read_at') IS DISTINCT FROM (to_jsonb(OLD)-'read_at')
    OR (OLD.read_at IS NOT NULL AND NEW.read_at IS DISTINCT FROM OLD.read_at) THEN
   RAISE EXCEPTION 'only first read time may change' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER patient_notification_immutable BEFORE UPDATE OR DELETE ON patient_notification
 FOR EACH ROW EXECUTE FUNCTION patient_notification_immutable();

CREATE FUNCTION register_patient_notification() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.envelope->>'schemaVersion'='1'
    AND NEW.envelope->>'eventType' IN ('AppointmentConfirmed','AppointmentCancelled','AppointmentRescheduled','WaitlistOfferCreated','WaitlistOfferTerminal','DelayImpactDetected')
    AND NEW.tenant_id ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
   IF NEW.envelope->>'tenantId' IS DISTINCT FROM NEW.tenant_id
      OR NEW.envelope->>'eventId' IS DISTINCT FROM NEW.event_id THEN
     RAISE EXCEPTION 'notification source identity mismatch' USING ERRCODE='23514';
   END IF;
   INSERT INTO notification_job(tenant_id,event_id,kind)
     VALUES(NEW.tenant_id::uuid,NEW.event_id,NEW.envelope->>'eventType');
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER register_patient_notification AFTER INSERT ON outbox_event
 FOR EACH ROW EXECUTE FUNCTION register_patient_notification();

-- Material delay changes need durable, distinct references, including A -> B -> A.
CREATE SEQUENCE patient_notice_delay_revision;
CREATE FUNCTION patient_notice_lock_delay_target() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 PERFORM id FROM exam_task WHERE tenant_id=NEW.tenant_id AND id=NEW.target_task_id FOR UPDATE;
 RETURN NEW;
END $$;
CREATE TRIGGER patient_notice_lock_delay_target BEFORE INSERT OR UPDATE ON exam_task_delay_impact
 FOR EACH ROW EXECUTE FUNCTION patient_notice_lock_delay_target();

CREATE FUNCTION patient_notice_delay_changed() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE rev bigint; eid text;
BEGIN
 IF TG_OP='UPDATE' AND ROW(NEW.active,NEW.extension_start,NEW.extension_end,NEW.subjects)
    IS NOT DISTINCT FROM ROW(OLD.active,OLD.extension_start,OLD.extension_end,OLD.subjects) THEN RETURN NEW; END IF;
 rev:=nextval('patient_notice_delay_revision');
 eid:='notice-delay-change:'||gen_random_uuid()::text;
 INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES(eid,NEW.tenant_id::text,
   jsonb_build_object('schemaVersion',1,'eventId',eid,'tenantId',NEW.tenant_id::text,
     'eventType','DelayImpactDetected','aggregateType','ExamTask','aggregateId',NEW.target_task_id::text,
     'aggregateVersion',NEW.source_task_version,'payload',jsonb_build_object('targetTaskId',NEW.target_task_id::text,
       'sourceTaskId',NEW.source_task_id::text,'sourceTaskVersion',NEW.source_task_version,
       'impactKind',NEW.impact_kind,'extensionStart',NEW.extension_start,'extensionEnd',NEW.extension_end,
       'detectionCutoff',NEW.detection_cutoff,'subjects',NEW.subjects,'active',NEW.active,'notificationRevision',rev)));
 RETURN NEW;
END $$;
CREATE TRIGGER patient_notice_delay_changed AFTER INSERT OR UPDATE ON exam_task_delay_impact
 FOR EACH ROW EXECUTE FUNCTION patient_notice_delay_changed();

CREATE FUNCTION patient_notice_clear_restored_impact() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF (OLD.recovery_status='AT_RISK' AND NEW.recovery_status='NONE')
    OR (OLD.status IS DISTINCT FROM NEW.status AND NEW.status IN ('COMPLETED','CANCELLED')) THEN
   UPDATE exam_task_delay_impact SET active=false WHERE tenant_id=NEW.tenant_id AND target_task_id=NEW.id AND active;
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER patient_notice_clear_restored_impact AFTER UPDATE ON exam_task
 FOR EACH ROW EXECUTE FUNCTION patient_notice_clear_restored_impact();
