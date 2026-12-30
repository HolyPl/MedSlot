package com.medslot.infrastructure.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medslot.infrastructure.booking.FulfillmentReadSupport;
import com.medslot.infrastructure.booking.HoldEventEnvelope;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Called only by the existing tenant-root fulfillment transaction, never by GET or a wall-clock poll. */
public final class DelayEstimateNotificationSupport {
    private DelayEstimateNotificationSupport() {}
    private static final ObjectMapper JSON=new ObjectMapper();
    public static Map<UUID,String> capture(JdbcTemplate jdbc,UUID tenant,UUID appointment,UUID changedTask) {
        var targets=jdbc.queryForList("""
            SELECT t.id FROM exam_task t JOIN exam_task src ON src.tenant_id=t.tenant_id AND src.id=?
            JOIN booking_hold h ON h.tenant_id=t.tenant_id AND h.id=t.hold_id
            WHERE t.tenant_id=? AND t.appointment_id=? AND t.status IN ('SCHEDULED','WAITING')
              AND (t.id=src.id OR EXISTS(SELECT 1 FROM exam_order_dependency d WHERE d.tenant_id=t.tenant_id
                AND d.order_id=h.order_id AND d.revision=h.order_revision AND d.item_id=t.item_id AND d.prerequisite_item_id=src.item_id))
              AND EXISTS(SELECT 1 FROM exam_task_delay_impact i WHERE i.tenant_id=t.tenant_id AND i.target_task_id=t.id AND i.active)
            ORDER BY t.id LIMIT 65
            """,UUID.class,changedTask,tenant,appointment);
        if(targets.size()>64)throw new IllegalStateException("bounded delay notification scope exceeded");
        if(targets.isEmpty())return Map.of();
        var view=FulfillmentReadSupport.readAppointmentFulfillmentInTx(jdbc,tenant,appointment);
        var result=new LinkedHashMap<UUID,String>();
        for(var t:view.tasks())if(targets.contains(t.taskId()))result.put(t.taskId(),
            t.prereqBlocked()||t.expectedStart()==null?"UNKNOWN":t.expectedStart().toString());
        return result;
    }
    public static void changedInTx(JdbcTemplate jdbc,TransactionalOutbox outbox,UUID tenant,UUID appointment,UUID changedTask,Map<UUID,String> before) {
        if(before.isEmpty())return;
        var after=capture(jdbc,tenant,appointment,changedTask);
        for(var item:after.entrySet()) {
            if(Objects.equals(before.get(item.getKey()),item.getValue()))continue;
            var impacts=jdbc.queryForList("SELECT * FROM exam_task_delay_impact WHERE tenant_id=? AND target_task_id=? AND active ORDER BY source_task_id,source_task_version,impact_kind LIMIT 1",tenant,item.getKey());
            if(impacts.isEmpty())continue;
            var i=impacts.getFirst();
            String eventId="notice-delay-estimate:"+UUID.randomUUID();
            long revision=jdbc.queryForObject("SELECT nextval('patient_notice_delay_revision')",Long.class);
            try {
                String original=HoldEventEnvelope.delayImpactDetected(tenant,(UUID)i.get("source_task_id"),((Number)i.get("source_task_version")).longValue(),item.getKey(),i.get("impact_kind").toString(),
                    time(i.get("extension_start")),time(i.get("extension_end")),time(i.get("detection_cutoff")),JSON.readValue(i.get("subjects").toString(),List.class));
                ObjectNode e=(ObjectNode)JSON.readTree(original);e.put("eventId",eventId);
                ((ObjectNode)e.get("payload")).put("notificationRevision",revision).put("active",true);
                outbox.append(tenant.toString(),eventId,e.toString());
            } catch(java.io.IOException invalid){throw new IllegalStateException("invalid durable impact",invalid);}
        }
    }
    private static Instant time(Object v){return v instanceof java.sql.Timestamp t?t.toInstant():((OffsetDateTime)v).toInstant();}
}
