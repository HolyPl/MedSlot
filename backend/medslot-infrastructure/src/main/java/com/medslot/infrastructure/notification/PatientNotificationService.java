package com.medslot.infrastructure.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.notification.PatientNoticeDecision;
import com.medslot.infrastructure.booking.FulfillmentReadSupport;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Authoritative, patient-only in-app delivery. Never derives patient identity from MQ. */
public final class PatientNotificationService {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final IdentityService identity;
    private final NotificationJobStore jobs;
    private final TransactionTemplate read;
    public static final Set<String> EVENTS=Set.of("AppointmentConfirmed","AppointmentCancelled","AppointmentRescheduled",
        "WaitlistOfferCreated","WaitlistOfferTerminal","DelayImpactDetected");
    public record Item(UUID id,String kind,String topicType,UUID objectId,String objectVersion,
                       Instant deliveredAt,Instant readAt,UUID correctionOf,boolean current,Map<String,Object> display) {}
    public record Page(List<Item> items,String nextCursor,long unreadCount) {}
    public record ReadResult(UUID id,Instant readAt) {}
    private record Fact(UUID patient,String topic,UUID object,long version,String kind,UUID change,
                        String key,Instant expires,Map<String,Object> display) {}
    public static final class NoticeException extends RuntimeException {
        private final int status; private final String code;
        public NoticeException(int status,String code) {super(code);this.status=status;this.code=code;}
        public int status(){return status;} public String code(){return code;}
    }
    public PatientNotificationService(DataSource ds,IdentityService identity) {
        this.jdbc=new JdbcTemplate(ds);this.identity=identity;this.jobs=new NotificationJobStore(ds);
        read=new TransactionTemplate(new DataSourceTransactionManager(ds));
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);read.setReadOnly(true);
    }
    public com.medslot.infrastructure.observation.Observation observation(){return identity.observation();}
    public NotificationJobStore jobs(){return jobs;}
    public int wake(String worker,UUID tenant,String eventId) {
        var claims=jobs.claim(worker,1,tenant,eventId);for(var c:claims)execute(c);return claims.size();
    }

    public int drain(String worker) {
        var claims=jobs.claim(worker,16);
        for(var claim:claims) execute(claim);
        return claims.size();
    }
    public void execute(NotificationJobStore.Claim claim) {
        execute(claim,()->{});
    }
    /** Test-only failure boundary within the real T2, following the existing transaction fault-hook pattern. */
    public void execute(NotificationJobStore.Claim claim,Runnable beforeResolveInTx) {
        try(var trace=identity.observation().event(claim.tenantId(),claim.eventId(),null)) {
            executeObserved(claim,beforeResolveInTx);
        }
    }
    private void executeObserved(NotificationJobStore.Claim claim,Runnable beforeResolveInTx) {
        // Probe is mandatory after an unknown local COMMIT: terminal rows cannot be claimed again.
        if(terminal(claim))return;
        try {
            jobs.complete(claim,j->{beforeResolveInTx.run();return resolveEvent(j,claim.tenantId(),claim.eventId(),true);},
                (j,fact)->persist(j,claim,fact));
        } catch(NotificationJobStore.StaleClaim ignored) {
            // A newer generation owns the job. Never reset its attempts, lease, or result.
        } catch(NoticeException invalid) {
            try {jobs.complete(claim,j->null,(j,x)->{},NotificationJobStore.Terminal.DEAD);}
            catch(NotificationJobStore.StaleClaim ignored) {}
        } catch(org.springframework.dao.DataAccessException failure) {
            // A connection error can mean COMMIT succeeded but its response was lost.
            // Always probe on a fresh connection before attempting a fenced retry.
            if(!terminal(claim)) {
                if(failure instanceof org.springframework.dao.DataIntegrityViolationException) {
                    try {jobs.complete(claim,j->null,(j,x)->{},NotificationJobStore.Terminal.DEAD);}
                    catch(NotificationJobStore.StaleClaim ignored) {}
                } else jobs.retry(claim);
            }
        } catch(org.springframework.transaction.TransactionException unknownCommit) {
            if(!terminal(claim))jobs.retry(claim);
        }
    }
    private boolean terminal(NotificationJobStore.Claim claim) {
        var rows=jdbc.queryForList("""
            SELECT j.state,EXISTS(SELECT 1 FROM patient_notification n WHERE n.tenant_id=j.tenant_id AND n.event_id=j.event_id) delivered
            FROM notification_job j WHERE j.tenant_id=? AND j.event_id=?
            """,claim.tenantId(),claim.eventId());
        if(rows.isEmpty())return true;
        String state=rows.getFirst().get("state").toString();
        if("DONE".equals(state) && !Boolean.TRUE.equals(rows.getFirst().get("delivered")))
            throw new IllegalStateException("notification receipt invariant violated");
        return Set.of("DONE","SUPPRESSED","DEAD").contains(state);
    }

    private NotificationJobStore.Terminal persist(JdbcTemplate j,NotificationJobStore.Claim claim,Fact fact) {
        if(fact==null){com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.NOTICE,com.medslot.infrastructure.observation.Observation.Outcome.REJECTED);return NotificationJobStore.Terminal.SUPPRESSED;}
        var previous=j.queryForList("""
            SELECT id,fact_key,topic_seq FROM patient_notification
            WHERE tenant_id=? AND patient_id=? AND topic_type=? AND topic_id=?
            ORDER BY topic_seq DESC LIMIT 1 FOR UPDATE
            """,claim.tenantId(),fact.patient(),fact.topic(),fact.object());
        var last=previous.isEmpty()?null:previous.getFirst();
        Instant now=now(j);
        var decision=PatientNoticeDecision.decide(true,true,new PatientNoticeDecision.Fact(fact.key(),fact.expires()),
            last==null?null:last.get("fact_key").toString(),now);
        if(decision.action()==PatientNoticeDecision.Action.SUPPRESS) return NotificationJobStore.Terminal.SUPPRESSED;
        // No reread of MQ values and no user-controlled body is persisted.
        long sequence=last==null?1:((Number)last.get("topic_seq")).longValue()+1;
        int inserted=j.update("""
            INSERT INTO patient_notification(tenant_id,id,patient_id,topic_type,topic_id,topic_seq,event_id,
                fact_key,object_version,kind,change_id,correction_of,display)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
            ON CONFLICT (tenant_id,patient_id,topic_type,topic_id,fact_key) DO NOTHING
            """,claim.tenantId(),UUID.randomUUID(),fact.patient(),fact.topic(),fact.object(),sequence,claim.eventId(),
            fact.key(),fact.version(),fact.kind(),fact.change(),last==null?null:last.get("id"),json(fact.display()));
        if(inserted==1){com.medslot.infrastructure.observation.Observation.committed(com.medslot.infrastructure.observation.Observation.Operation.NOTICE,com.medslot.infrastructure.observation.Observation.Outcome.COMMITTED);return NotificationJobStore.Terminal.DONE;}
        var covered=j.queryForList("""
            SELECT event_id FROM patient_notification WHERE tenant_id=? AND patient_id=? AND topic_type=? AND topic_id=? AND fact_key=?
            """,claim.tenantId(),fact.patient(),fact.topic(),fact.object(),fact.key());
        if(covered.size()!=1)throw new IllegalStateException("unproven notification insertion conflict");
        return claim.eventId().equals(covered.getFirst().get("event_id"))?NotificationJobStore.Terminal.DONE:NotificationJobStore.Terminal.SUPPRESSED;
    }

    private Fact resolveEvent(JdbcTemplate j,UUID tenant,String eventId,boolean lock) {
        var rows=j.queryForList("SELECT envelope::text FROM outbox_event WHERE event_id=? AND tenant_id=?",eventId,tenant.toString());
        if(rows.size()!=1) throw new NoticeException(409,"INVALID_SOURCE");
        JsonNode e=node(rows.getFirst().get("envelope").toString());
        String kind=e.path("eventType").asText();
        if(!EVENTS.contains(kind) || !e.path("schemaVersion").isInt() || e.path("schemaVersion").asInt()!=1
            || !tenant.toString().equals(e.path("tenantId").asText()) || !eventId.equals(e.path("eventId").asText()))
            throw new NoticeException(409,"INVALID_SOURCE");
        UUID object;
        try {object=UUID.fromString(e.path("aggregateId").asText());}
        catch(IllegalArgumentException ex){throw new NoticeException(409,"INVALID_SOURCE");}
        if(kind.startsWith("Appointment")) return appointment(j,tenant,object,lock);
        if(kind.startsWith("WaitlistOffer")) return offer(j,tenant,object,lock);
        return delay(j,tenant,object,lock);
    }
    /** Retry may only requeue the original, still-current fact, never borrow an old event for a newer fact. */
    boolean retryableSourceInTx(JdbcTemplate j,UUID tenant,String eventId) {
        Fact fact=resolveEvent(j,tenant,eventId,true);
        if(fact==null || fact.expires()!=null&&!now(j).isBefore(fact.expires()))return false;
        JsonNode source=node(j.queryForObject("SELECT envelope::text FROM outbox_event WHERE event_id=? AND tenant_id=?",String.class,eventId,tenant.toString()));
        String kind=source.path("eventType").asText();
        boolean same=switch(kind) {
            case "AppointmentConfirmed"->fact.change()==null;
            case "AppointmentCancelled","AppointmentRescheduled"->fact.change()!=null&&fact.change().toString().equals(source.path("payload").path("changeId").asText());
            case "WaitlistOfferCreated"->"WAITLIST_INVITATION".equals(fact.kind())&&fact.version()==source.path("aggregateVersion").asLong();
            case "WaitlistOfferTerminal"->"WAITLIST_OFFER_EXPIRED".equals(fact.kind())&&"EXPIRED".equals(source.path("payload").path("state").asText())&&fact.version()==source.path("aggregateVersion").asLong();
            case "DelayImpactDetected"->source.path("payload").path("notificationRevision").asLong(-1)==fact.version();
            default->false;
        };
        if(!same)return false;
        Long sent=j.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND (event_id=? OR (patient_id=? AND topic_type=? AND topic_id=? AND fact_key=?))",Long.class,tenant,eventId,fact.patient(),fact.topic(),fact.object(),fact.key());
        return sent==0;
    }
    private Fact appointment(JdbcTemplate j,UUID tenant,UUID id,boolean lock) {
        return appointment(j,tenant,id,lock,null);
    }
    private Fact appointment(JdbcTemplate j,UUID tenant,UUID id,boolean lock,ReadBatch batch) {
        var rows=readRows(j,batch,"appointment","id",id,"SELECT * FROM appointment WHERE tenant_id=? AND id=?"+(lock?" FOR UPDATE":""),tenant,id);
        if(rows.isEmpty()) throw new NoticeException(409,"INVALID_OWNER");
        var a=rows.getFirst(); UUID patient=(UUID)a.get("patient_id");
        // Appointment.version also changes on fulfillment: only APPLIED changes advance this topic.
        var changes=readRows(j,batch,"appointment_change","appointment_id",id,"SELECT * FROM appointment_change WHERE tenant_id=? AND appointment_id=? AND state='APPLIED' ORDER BY result_version DESC LIMIT 1"+(lock?" FOR UPDATE":""),tenant,id);
        UUID change=null;long version=1;String kind="APPOINTMENT_CONFIRMED",key="confirmed:"+id;
        List<String> cancelled=new ArrayList<>();
        if(!changes.isEmpty()) {
            var c=changes.getFirst();change=(UUID)c.get("id");version=((Number)c.get("result_version")).longValue();
            key="change:"+change;
            kind="CANCEL".equals(c.get("action"))?"APPOINTMENT_CANCELLED":"RECOVERY".equals(c.get("purpose"))?"RECOVERY_RESULT":"APPOINTMENT_RESCHEDULED";
            if("CANCEL".equals(c.get("action"))) for(JsonNode t:node(c.get("affected_task_ids").toString())) cancelled.add(t.asText());
        }
        var tasks=readRows(j,batch,"appointment_tasks","appointment_id",id,"""
            SELECT t.id,t.item_id,t.status,h.service_start,h.service_end FROM exam_task t
            JOIN hold_item h ON h.tenant_id=t.tenant_id AND h.hold_id=t.hold_id AND h.item_id=t.item_id
            WHERE t.tenant_id=? AND t.appointment_id=? ORDER BY t.id
            """+(lock?" FOR UPDATE OF t,h":""),tenant,id);
        if(tasks.isEmpty()) throw new NoticeException(409,"UNPROVEN_PLAN");
        if(changes.isEmpty()) {
            var plans=j.queryForList("SELECT canonical_plan::text FROM booking_hold WHERE tenant_id=? AND id=?",tenant,a.get("hold_id"));
            if(plans.size()!=1)throw new NoticeException(409,"UNPROVEN_PLAN");
            JsonNode items=node(plans.getFirst().get("canonical_plan").toString()).path("items");
            if(items.size()!=tasks.size())throw new NoticeException(409,"UNPROVEN_PLAN");
            for(JsonNode item:items) {
                if(!item.path("serviceStartMicros").canConvertToLong())throw new NoticeException(409,"UNPROVEN_PLAN");
                boolean valid=tasks.stream().anyMatch(t->t.get("item_id").toString().equals(item.path("itemId").asText())
                    && micros(time(t.get("service_start")))==item.path("serviceStartMicros").asLong());
                if(!valid)throw new NoticeException(409,"UNPROVEN_PLAN");
            }
        }
        if(!changes.isEmpty()) {
            var c=changes.getFirst();
            if("CANCEL".equals(c.get("action"))) {
                for(String task:cancelled) if(tasks.stream().noneMatch(t->task.equals(t.get("id").toString()) && "CANCELLED".equals(t.get("status"))))
                    throw new NoticeException(409,"UNPROVEN_PLAN");
            } else for(JsonNode planned:node(c.get("new_snapshot").toString()).path("tasks")) {
                var actual=tasks.stream().filter(t->t.get("id").toString().equals(planned.path("taskId").asText())).findFirst();
                if(actual.isEmpty() || micros(time(actual.get().get("service_start")))!=planned.path("serviceStartMicros").asLong()
                    || micros(time(actual.get().get("service_end")))!=planned.path("serviceEndMicros").asLong())
                    throw new NoticeException(409,"UNPROVEN_PLAN");
            }
        }
        List<Map<String,Object>> schedule=new ArrayList<>();
        for(var t:tasks) if(!"CANCELLED".equals(t.get("status"))) schedule.add(Map.of("taskId",t.get("id").toString(),"start",time(t.get("service_start")).toString(),"end",time(t.get("service_end")).toString()));
        Collections.sort(cancelled);
        var display=new TreeMap<String,Object>();display.put("code",kind);display.put("appointmentId",id.toString());
        display.put("tasks",schedule);display.put("cancelledTaskIds",cancelled);
        return new Fact(patient,"APPOINTMENT",id,version,kind,change,key,null,display);
    }
    private Fact offer(JdbcTemplate j,UUID tenant,UUID id,boolean lock) {
        return offer(j,tenant,id,lock,null);
    }
    private Fact offer(JdbcTemplate j,UUID tenant,UUID id,boolean lock,ReadBatch batch) {
        // Existing writes lock entry before offer. Preserve that order.
        var refs=readRows(j,batch,"waitlist_offer","id",id,"SELECT entry_id FROM waitlist_offer WHERE tenant_id=? AND id=?",tenant,id);
        if(refs.isEmpty()) throw new NoticeException(409,"INVALID_OWNER");
        var entries=readRows(j,batch,"waitlist_entry","id",refs.getFirst().get("entry_id"),"SELECT * FROM waitlist_entry WHERE tenant_id=? AND id=?"+(lock?" FOR UPDATE":""),tenant,refs.getFirst().get("entry_id"));
        var offers=readRows(j,batch,"waitlist_offer","id",id,"SELECT * FROM waitlist_offer WHERE tenant_id=? AND id=?"+(lock?" FOR UPDATE":""),tenant,id);
        if(entries.size()!=1 || offers.size()!=1) throw new NoticeException(409,"INVALID_OWNER");
        var o=offers.getFirst();var entry=entries.getFirst();
        String state=o.get("state").toString();boolean expired="EXPIRED".equals(state);
        Instant expires=time(o.get("expires_at"));
        if(!expired && (!"PENDING".equals(state) || !now(j).isBefore(expires))) return null;
        if(!expired && (!"INVITED".equals(entry.get("state")) || !entry.get("mode").equals(o.get("offer_mode"))))return null;
        if(!expired && "NEW".equals(o.get("offer_mode"))) {
            var holds=j.queryForList("SELECT state,expires_at,patient_id,order_id FROM booking_hold WHERE tenant_id=? AND id=?"+(lock?" FOR UPDATE":""),tenant,o.get("hold_id"));
            if(holds.size()!=1 || !"HELD".equals(holds.getFirst().get("state")) || !now(j).isBefore(time(holds.getFirst().get("expires_at")))
                || !entry.get("patient_id").equals(holds.getFirst().get("patient_id")) || !entry.get("order_id").equals(holds.getFirst().get("order_id"))) return null;
        }
        if(!expired && "CHANGE".equals(o.get("offer_mode"))) {
            var changes=j.queryForList("SELECT * FROM appointment_change WHERE tenant_id=? AND id=?"+(lock?" FOR UPDATE":""),tenant,o.get("change_id"));
            if(changes.size()!=1) return null;
            var c=changes.getFirst();
            var appointments=j.queryForList("SELECT version,status FROM appointment WHERE tenant_id=? AND id=?"+(lock?" FOR UPDATE":""),tenant,c.get("appointment_id"));
            if(!"VERIFIED".equals(c.get("state")) || !"WAITLIST".equals(c.get("purpose"))
                || !id.equals(c.get("waitlist_offer_id")) || !entry.get("patient_id").equals(c.get("patient_id"))
                || !now(j).isBefore(time(c.get("expires_at"))) || appointments.size()!=1
                || !c.get("expected_version").equals(appointments.getFirst().get("version"))
                || !"CONFIRMED".equals(appointments.getFirst().get("status"))) return null;
            // CHANGE reserves positive deltas rather than a second booking_hold.
            JsonNode delta=node(o.get("delta_snapshot").toString());
            if(!delta.isObject() || delta.isEmpty()) return null;
            long spans=j.queryForObject("SELECT count(*) FROM booking_span_guard WHERE tenant_id=? AND offer_id=? AND source_kind='WAITLIST_DELTA'",Long.class,tenant,id);
            if(spans!=delta.path("addedSpans").size()) return null;
            for(JsonNode q:delta.path("addedQuantities")) {
                String table="STOCK".equals(q.path("kind").asText())?"waitlist_delta_stock_reservation":"waitlist_delta_quota_reservation";
                String bucket="STOCK".equals(q.path("kind").asText())?"consumable_id":"bucket_id";
                Long reserved=j.queryForObject("SELECT coalesce(sum(quantity),0) FROM "+table+" WHERE tenant_id=? AND offer_id=? AND "+bucket+"=? AND released_at IS NULL AND converted_at IS NULL",Long.class,tenant,id,UUID.fromString(q.path("bucketId").asText()));
                if(reserved!=q.path("quantity").asLong())return null;
            }
        }
        String kind=expired?"WAITLIST_OFFER_EXPIRED":"WAITLIST_INVITATION";
        long version=((Number)o.get("version")).longValue();
        return new Fact((UUID)entry.get("patient_id"),"OFFER",id,version,kind,null,"offer:"+id+":"+version,
            expired?null:expires,Map.of("code",kind,"offerId",id.toString(),"mode",entry.get("mode").toString(),"expiresAt",expires.toString(),"canAccept",!expired));
    }
    private Fact delay(JdbcTemplate j,UUID tenant,UUID id,boolean lock) {
        return delay(j,tenant,id,lock,null);
    }
    private Fact delay(JdbcTemplate j,UUID tenant,UUID id,boolean lock,ReadBatch batch) {
        var tasks=readRows(j,batch,"exam_task","id",id,"SELECT * FROM exam_task WHERE tenant_id=? AND id=?"+(lock?" FOR UPDATE":""),tenant,id);
        if(tasks.size()!=1) throw new NoticeException(409,"INVALID_OWNER");
        var t=tasks.getFirst();
        var impacts=readRows(j,batch,"exam_task_delay_impact","target_task_id",id,"""
            SELECT source_task_id,source_task_version,impact_kind,extension_end FROM exam_task_delay_impact
            WHERE tenant_id=? AND target_task_id=? AND active ORDER BY source_task_id,source_task_version,impact_kind
            """,tenant,id);
        var view=FulfillmentReadSupport.readAppointmentFulfillmentInTx(j,tenant,(UUID)t.get("appointment_id"));
        var target=view.tasks().stream().filter(x->x.taskId().equals(id)).findFirst().orElseThrow(()->new NoticeException(409,"UNPROVEN_PLAN"));
        boolean risk=!impacts.isEmpty();
        String kind=risk?"DELAY_RISK":"DELAY_CLEARED";
        var display=new TreeMap<String,Object>();display.put("code",kind);display.put("taskId",id.toString());
        boolean provenEstimate=risk && !target.prereqBlocked() && !"IN_SERVICE".equals(target.status())
            && target.expectedStart()!=null && target.currentPlannedStart()!=null
            && target.expectedStart().isAfter(target.currentPlannedStart());
        if(provenEstimate) display.put("expectedStart",target.expectedStart().toString());
        // The shared expectedEnd for an unstarted task uses max(expectedStart, now).
        // It is a live view, not a durable estimate, and must not enter a notification digest.
        if(risk && !provenEstimate) display.put("estimateStatus","PENDING_VERIFICATION");
        display.put("estimateOnly",true);
        // Revision is attached only to material impact writes by V60, never to reads or wall-clock ticks.
        Long revision=j.queryForObject("""
            SELECT coalesce(max((envelope->'payload'->>'notificationRevision')::bigint),0) FROM outbox_event
            WHERE tenant_id=? AND envelope->>'eventType'='DelayImpactDetected' AND envelope->>'aggregateId'=?
            AND envelope->'payload'->>'notificationRevision' IS NOT NULL
            """,Long.class,tenant.toString(),id.toString());
        if(!risk && revision==0) return null;
        return new Fact((UUID)t.get("patient_id"),"DELAY",id,Math.max(1,revision),kind,null,
            "delay:"+id+":"+revision+":"+IdentityService.digest(json(display)),null,display);
    }

    private record ReadBatch(Map<String,List<Map<String,Object>>> tables) {}
    private static List<Map<String,Object>> readRows(JdbcTemplate j,ReadBatch batch,String table,String key,Object id,String sql,Object... args) {
        if(batch!=null && batch.tables().containsKey(table))return batch.tables().get(table).stream().filter(r->id.equals(r.get(key))).toList();
        return j.queryForList(sql,args);
    }
    private List<Map<String,Object>> batchQuery(String sql,UUID tenant,Collection<?> ids) {
        if(ids.isEmpty())return List.of();
        var args=new ArrayList<Object>();args.add(tenant);args.addAll(ids);
        return jdbc.queryForList(sql.replace("{ids}",String.join(",",Collections.nCopies(ids.size(),"?"))),args.toArray());
    }
    private ReadBatch readBatch(UUID tenant,List<Map<String,Object>> page) {
        var ids=new HashMap<String,Set<Object>>();
        for(var r:page)ids.computeIfAbsent(r.get("topic_type").toString(),x->new HashSet<>()).add(r.get("topic_id"));
        var tables=new HashMap<String,List<Map<String,Object>>>();
        var appts=ids.getOrDefault("APPOINTMENT",Set.of());
        tables.put("appointment",batchQuery("SELECT * FROM appointment WHERE tenant_id=? AND id IN ({ids})",tenant,appts));
        tables.put("appointment_change",batchQuery("SELECT DISTINCT ON(appointment_id) * FROM appointment_change WHERE tenant_id=? AND appointment_id IN ({ids}) AND state='APPLIED' ORDER BY appointment_id,result_version DESC",tenant,appts));
        tables.put("appointment_tasks",batchQuery("SELECT t.id,t.item_id,t.appointment_id,t.status,h.service_start,h.service_end FROM exam_task t JOIN hold_item h ON (h.tenant_id,h.hold_id,h.item_id)=(t.tenant_id,t.hold_id,t.item_id) WHERE t.tenant_id=? AND t.appointment_id IN ({ids}) ORDER BY t.id",tenant,appts));
        var offers=batchQuery("SELECT * FROM waitlist_offer WHERE tenant_id=? AND id IN ({ids})",tenant,ids.getOrDefault("OFFER",Set.of()));
        tables.put("waitlist_offer",offers);
        tables.put("waitlist_entry",batchQuery("SELECT * FROM waitlist_entry WHERE tenant_id=? AND id IN ({ids})",tenant,offers.stream().map(r->r.get("entry_id")).distinct().toList()));
        var targets=ids.getOrDefault("DELAY",Set.of());
        tables.put("exam_task",batchQuery("SELECT * FROM exam_task WHERE tenant_id=? AND id IN ({ids})",tenant,targets));
        tables.put("exam_task_delay_impact",batchQuery("SELECT * FROM exam_task_delay_impact WHERE tenant_id=? AND target_task_id IN ({ids}) AND active ORDER BY source_task_id,source_task_version,impact_kind",tenant,targets));
        return new ReadBatch(tables);
    }

    public Page list(Actor actor,UUID tenant,boolean unreadOnly,int limit,String cursor) {
        if(limit<1 || limit>50) throw new NoticeException(400,"INVALID_LIMIT");
        return read.execute(st->{
            UUID patient=self(actor,tenant);Instant before=Instant.parse("9999-12-31T00:00:00Z");UUID beforeId=new UUID(-1,-1);
            if(cursor!=null) {
                try {
                    String[] p=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split("\\|",-1);
                    if(p.length!=5 || !tenant.toString().equals(p[0]) || !patient.toString().equals(p[1]) || !Boolean.toString(unreadOnly).equals(p[2])) throw new IllegalArgumentException();
                    before=Instant.parse(p[3]);beforeId=UUID.fromString(p[4]);
                } catch(RuntimeException e){throw new NoticeException(400,"INVALID_CURSOR");}
            }
            var rows=jdbc.queryForList("""
                SELECT * FROM patient_notification WHERE tenant_id=? AND patient_id=? AND (?=false OR read_at IS NULL)
                  AND (delivered_at,id)<(?,?) ORDER BY delivered_at DESC,id DESC LIMIT ?
                """,tenant,patient,unreadOnly,OffsetDateTime.ofInstant(before,ZoneOffset.UTC),beforeId,limit+1);
            boolean more=rows.size()>limit;if(more) rows=new ArrayList<>(rows.subList(0,limit));
            var items=new ArrayList<Item>();
            // Resolve each distinct topic once within the same RR snapshot, including history pages.
            ReadBatch batch=readBatch(tenant,rows);
            var currentByTopic=new HashMap<String,Fact>();
            for(var row:rows) {
                String topic=row.get("topic_type")+":"+row.get("topic_id");
                if(!currentByTopic.containsKey(topic)) {
                    UUID id=(UUID)row.get("topic_id");
                    try {
                        Fact fact=switch(row.get("topic_type").toString()) {
                            case "APPOINTMENT"->appointment(jdbc,tenant,id,false,batch);
                            case "OFFER"->offer(jdbc,tenant,id,false,batch);
                            case "DELAY"->delay(jdbc,tenant,id,false,batch);
                            default->throw new NoticeException(503,"NOTICE_AUTHORITY_UNAVAILABLE");
                        };
                        currentByTopic.put(topic,fact);
                    } catch(NoticeException invalid){throw new NoticeException(503,"NOTICE_AUTHORITY_UNAVAILABLE");}
                }
            }
            for(var row:rows) {
                Fact current=currentByTopic.get(row.get("topic_type")+":"+row.get("topic_id"));
                boolean valid=current!=null && current.key().equals(row.get("fact_key")) && (current.expires()==null || now(jdbc).isBefore(current.expires()));
                Map<String,Object> display=valid?current.display():Map.of("code","SUPERSEDED","historical",true);
                items.add(new Item((UUID)row.get("id"),row.get("kind").toString(),row.get("topic_type").toString(),(UUID)row.get("topic_id"),row.get("object_version").toString(),time(row.get("delivered_at")),time(row.get("read_at")),(UUID)row.get("correction_of"),valid,display));
            }
            String next=null;
            if(more && !items.isEmpty()) {var last=items.getLast();next=Base64.getUrlEncoder().withoutPadding().encodeToString((tenant+"|"+patient+"|"+unreadOnly+"|"+last.deliveredAt()+"|"+last.id()).getBytes(StandardCharsets.UTF_8));}
            long unread=jdbc.queryForObject("SELECT count(*) FROM patient_notification WHERE tenant_id=? AND patient_id=? AND read_at IS NULL",Long.class,tenant,patient);
            return new Page(List.copyOf(items),next,unread);
        });
    }
    public ReadResult markRead(Actor actor,UUID tenant,UUID id) {
        try {
            return identity.withPatientHoldTransaction(actor,tenant,ctx->{
                var rows=ctx.jdbc().queryForList("UPDATE patient_notification SET read_at=coalesce(read_at,clock_timestamp()) WHERE tenant_id=? AND patient_id=? AND id=? RETURNING read_at",tenant,ctx.identity().patientId(),id);
                if(rows.isEmpty()) throw new NoticeException(404,"NOTIFICATION_NOT_FOUND");
                return new ReadResult(id,time(rows.getFirst().get("read_at")));
            });
        } catch(IdentityService.Denied e){throw new NoticeException(403,"FORBIDDEN");}
    }
    private UUID self(Actor actor,UUID tenant) {
        if(actor==null) throw new NoticeException(401,"UNAUTHENTICATED");
        if(!tenant.equals(actor.tenantId())) throw new NoticeException(403,"FORBIDDEN");
        try {var s=identity.currentIdentity(actor);if(!s.roles().contains("PATIENT") || s.patientId()==null) throw new NoticeException(403,"FORBIDDEN");return s.patientId();}
        catch(IdentityService.Denied e){throw new NoticeException(403,"FORBIDDEN");}
    }
    private static Instant now(JdbcTemplate j){return j.queryForObject("SELECT clock_timestamp()",OffsetDateTime.class).toInstant();}
    private static long micros(Instant t){return Math.addExact(Math.multiplyExact(t.getEpochSecond(),1000000),t.getNano()/1000);}
    private static Instant time(Object o){if(o==null)return null;if(o instanceof OffsetDateTime t)return t.toInstant();if(o instanceof java.sql.Timestamp t)return t.toInstant();return Instant.parse(o.toString());}
    private static JsonNode node(String s){try{return JSON.readTree(s);}catch(Exception e){throw new NoticeException(409,"INVALID_SOURCE");}}
    private static String json(Object o){try{return JSON.writeValueAsString(o);}catch(Exception e){throw new NoticeException(409,"INVALID_DISPLAY");}}
}
