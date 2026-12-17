package com.medslot.infrastructure.identity;

import com.medslot.infrastructure.identity.IdentityService.*;
import java.util.*;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;

/** D-owned append-only rule and order persistence. Caller holds tenant -> authority locks in its JDBC transaction. */
final class ExamOrderSupport {
    private final IdentityService service;
    private final JdbcTemplate jdbc;
    ExamOrderSupport(IdentityService service,JdbcTemplate jdbc){this.service=service;this.jdbc=jdbc;}
    RuleSnapshot rule(Actor a,UUID ref){
        var rows=jdbc.query("SELECT * FROM exam_rule_snapshot WHERE tenant_id=? AND id=?",
            (r,n)->new RuleSnapshot(r.getObject("id",UUID.class),r.getObject("exam_item_id",UUID.class),r.getLong("source_version"),
                r.getInt("format_version"),r.getString("payload"),r.getString("digest"),r.getObject("published_by",UUID.class),
                r.getTimestamp("effective_at").toInstant(),r.getString("change_reason")),a.tenantId(),ref);
        if(rows.isEmpty())throw new NotFound();return rows.getFirst();
    }
    UUID latest(Actor a,UUID exam){
        var rows=jdbc.query("""
            WITH tick AS MATERIALIZED (SELECT clock_timestamp() AS sampled_at)
            SELECT s.id, s.source_version, s.effective_at, tick.sampled_at
            FROM exam_rule_snapshot s CROSS JOIN tick
            WHERE s.tenant_id=? AND s.exam_item_id=?
            ORDER BY s.source_version DESC
            LIMIT 1
            """, (r,n)->new LatestCandidate(r.getObject(1,UUID.class), r.getLong(2),
                r.getObject(3,java.time.OffsetDateTime.class).toInstant(),
                r.getObject(4,java.time.OffsetDateTime.class).toInstant()), a.tenantId(), exam);
        if(rows.isEmpty())throw new Conflict();
        var top=rows.getFirst();
        if(!top.effectiveAt().isAfter(top.sampledAt())) return top.id();
        // Re-sample once inside the same transaction without sleeping or falling back to an older version.
        Instant resampled=jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime.class).toInstant();
        if(!top.effectiveAt().isAfter(resampled)) return top.id();
        throw new ClockUncertain(top.sourceVersion(), top.effectiveAt(), resampled, "ExamOrderSupport.latest");
    }
    private record LatestCandidate(UUID id, long sourceVersion, Instant effectiveAt, Instant sampledAt) {}
    private String rows(Actor a,UUID exam,String table,String sort){
        // Table/order identifiers are fixed private call-site constants, never request input.
        return jdbc.queryForObject("SELECT COALESCE(jsonb_agg(to_jsonb(x)-'tenant_id'-'exam_item_id' ORDER BY "+sort+"),'[]'::jsonb)::text FROM "+table+" x WHERE tenant_id=? AND exam_item_id=?",String.class,a.tenantId(),exam);
    }
    RuleSnapshot publish(Actor a,UUID exam,long version,String reason){
        if(version<1 || reason==null || reason.isBlank() || reason.length()>500)throw new IllegalArgumentException();
        var item=service.examItem(a,a.tenantId(),exam);
        if(item.version()!=version)throw new Conflict();
        var duration=service.examItemDuration(a,a.tenantId(),exam);
        var need=service.examResourceRequirements(a,a.tenantId(),exam);
        var offsets=service.examOccupationOffsets(a,a.tenantId(),exam);
        var policies=new ResourcePolicySupport(service,jdbc);
        var policy=policies.read(a,exam);
        if(duration.serviceDurationSeconds()==null || !need.configured() || !offsets.configured() || !policy.configured() || policy.combinations().isEmpty())throw new Conflict();
        policies.validatePublication(a,exam,policy,need);
        if(!jdbc.queryForList("SELECT id FROM exam_rule_snapshot WHERE tenant_id=? AND exam_item_id=? AND source_version=?",a.tenantId(),exam,version).isEmpty())throw new Conflict();
        var combos=jdbc.queryForObject("""
            SELECT jsonb_agg(jsonb_build_object('id',c.id,
              'equipmentIds',COALESCE((SELECT jsonb_agg(resource_id ORDER BY resource_id) FROM exam_combination_equipment m WHERE (m.tenant_id,m.exam_item_id,m.combination_id)=(c.tenant_id,c.exam_item_id,c.id)),'[]'::jsonb),
              'staffResourceIds',COALESCE((SELECT jsonb_agg(resource_id ORDER BY resource_id) FROM exam_combination_staff m WHERE (m.tenant_id,m.exam_item_id,m.combination_id)=(c.tenant_id,c.exam_item_id,c.id)),'[]'::jsonb),
              'roomIds',COALESCE((SELECT jsonb_agg(resource_id ORDER BY resource_id) FROM exam_combination_room m WHERE (m.tenant_id,m.exam_item_id,m.combination_id)=(c.tenant_id,c.exam_item_id,c.id)),'[]'::jsonb)) ORDER BY c.id)::text
            FROM exam_resource_combination c WHERE tenant_id=? AND exam_item_id=?
            """,String.class,a.tenantId(),exam);
        String payload=jdbc.queryForObject("""
            SELECT jsonb_build_object('formatVersion',2,'exam',jsonb_build_object('id',e.id,'tenant_id',e.tenant_id,
              'code',e.code,'name',e.name,'category_code',e.category_code,'description',e.description,
              'version',e.version,'service_duration_seconds',e.service_duration_seconds),'roomQuantity',?,
              'equipment',?::jsonb,'staff',?::jsonb,'offsets',?::jsonb,'dependencies',?::jsonb,
              'combinations',?::jsonb,'substitutions',?::jsonb,
              'bookingPolicy',(SELECT to_jsonb(p)-'tenant_id'-'exam_item_id' FROM exam_booking_policy p WHERE (p.tenant_id,p.exam_item_id)=(e.tenant_id,e.id)),
              'consumableNeeds',COALESCE((SELECT jsonb_agg(to_jsonb(n)-'tenant_id'-'exam_item_id' ORDER BY consumable_id) FROM exam_consumable_need n WHERE (n.tenant_id,n.exam_item_id)=(e.tenant_id,e.id)),'[]'::jsonb))::text FROM exam_item e WHERE tenant_id=? AND id=?
            """,String.class,need.roomQuantity(),rows(a,exam,"exam_equipment_need","capability_code"),
            rows(a,exam,"exam_staff_need","kind"),rows(a,exam,"exam_occupation_offset","resource_kind"),
            rows(a,exam,"exam_item_dependency","prerequisite_exam_item_id"),combos,
            rows(a,exam,"exam_policy_substitution","combination_id,resource_kind,source_id,target_id"),a.tenantId(),exam);
        UUID ref=UUID.randomUUID();
        jdbc.update("INSERT INTO exam_rule_snapshot(tenant_id,id,exam_item_id,source_version,format_version,payload,digest,published_by,change_reason) VALUES (?,?,?,?,2,?::jsonb,?,?,?)",
            a.tenantId(),ref,exam,version,payload,IdentityService.digest(payload),a.id(),reason.trim());
        return rule(a,ref);
    }
    List<RuleSnapshot> history(Actor a,UUID exam,int limit,int offset){
        service.examItem(a,a.tenantId(),exam);
        if(limit<1 || limit>100 || offset<0 || offset>10000)throw new IllegalArgumentException();
        return jdbc.query("SELECT id FROM exam_rule_snapshot WHERE tenant_id=? AND exam_item_id=? ORDER BY source_version DESC LIMIT ? OFFSET ?",
            (r,n)->r.getObject(1,UUID.class),a.tenantId(),exam,limit,offset).stream().map(id->rule(a,id)).toList();
    }
    private long revision(Actor a,UUID order){
        var values=jdbc.query("SELECT id FROM exam_order WHERE tenant_id=? AND id=? FOR UPDATE",(r,n)->r.getObject(1,UUID.class),a.tenantId(),order);
        if(values.isEmpty())throw new NotFound();
        Long revision=jdbc.queryForObject("SELECT max(revision) FROM exam_order_revision WHERE tenant_id=? AND order_id=?",Long.class,a.tenantId(),order);
        if(revision==null)throw new Conflict();return revision;
    }
    ExamOrder read(Actor a,UUID order,Long requested){
        long current=revision(a,order);long rev=requested==null?current:requested;
        if(rev<1 || rev>current)throw new NotFound();
        var head=jdbc.queryForMap("SELECT * FROM exam_order WHERE tenant_id=? AND id=?",a.tenantId(),order);
        var metadata=jdbc.queryForMap("SELECT * FROM exam_order_revision WHERE tenant_id=? AND order_id=? AND revision=?",a.tenantId(),order,rev);
        var items=jdbc.query("SELECT item_id,exam_item_id,rule_ref FROM exam_order_rule_binding WHERE tenant_id=? AND order_id=? AND revision=? ORDER BY item_id",
            (r,n)->{
                UUID id=r.getObject(1,UUID.class);var snap=rule(a,r.getObject(3,UUID.class));
                var dependencies=jdbc.query("SELECT prerequisite_item_id,min_gap_seconds FROM exam_order_dependency WHERE tenant_id=? AND order_id=? AND revision=? AND item_id=? ORDER BY prerequisite_item_id",
                    (edge,k)->new OrderDependency(edge.getObject(1,UUID.class),edge.getInt(2)),a.tenantId(),order,rev,id);
                return new OrderItem(id,r.getObject(2,UUID.class),snap,List.copyOf(dependencies));
            },a.tenantId(),order,rev);
        boolean currentRules=rev==current && items.stream().allMatch(i->i.rule().id().equals(latest(a,i.examItemId())));
        return new ExamOrder(order,a.tenantId(),(UUID)head.get("patient_id"),(UUID)head.get("created_by"),
            ((java.sql.Timestamp)head.get("created_at")).toInstant(),rev,(UUID)metadata.get("created_by"),
            ((java.sql.Timestamp)metadata.get("created_at")).toInstant(),currentRules,List.copyOf(items));
    }
    private void validateInputs(List<OrderItemInput> inputs){
        if(inputs==null || inputs.isEmpty() || inputs.size()>100)throw new IllegalArgumentException();
        var keys=new HashSet<UUID>();
        for(var i:inputs)if(i==null || i.id()==null || i.examItemId()==null || !keys.add(i.id()) || i.prerequisiteItemIds()==null ||
            i.prerequisiteItemIds().size()>100 || i.prerequisiteItemIds().stream().anyMatch(Objects::isNull) ||
            new HashSet<>(i.prerequisiteItemIds()).size()!=i.prerequisiteItemIds().size() || i.prerequisiteItemIds().contains(i.id()))throw new IllegalArgumentException();
    }
    ExamOrder create(Actor a,UUID order,UUID patient,List<OrderItemInput> inputs){
        validateInputs(inputs);service.patient(a,a.tenantId(),patient);
        if(order==null)throw new IllegalArgumentException();
        if(!jdbc.queryForList("SELECT id FROM exam_order WHERE tenant_id=? AND id=?",a.tenantId(),order).isEmpty())throw new Conflict();
        jdbc.update("INSERT INTO exam_order(tenant_id,id,patient_id,created_by) VALUES (?,?,?,?)",a.tenantId(),order,patient,a.id());
        for(var i:inputs){service.examItem(a,a.tenantId(),i.examItemId());
            jdbc.update("INSERT INTO exam_order_item VALUES (?,?,?,?)",a.tenantId(),order,i.id(),i.examItemId());}
        bind(a,order,1,inputs);return read(a,order,null);
    }
    ExamOrder refresh(Actor a,UUID order,long expected,List<OrderItemInput> inputs){
        validateInputs(inputs);
        var old=read(a,order,null);
        if(expected<1 || old.revision()!=expected)throw new Conflict();
        var original=new HashMap<UUID,UUID>();old.items().forEach(i->original.put(i.id(),i.examItemId()));
        var requested=new HashMap<UUID,UUID>();inputs.forEach(i->requested.put(i.id(),i.examItemId()));
        if(!original.equals(requested))throw new Conflict();
        bind(a,order,expected+1,inputs);return read(a,order,null);
    }
    private void bind(Actor a,UUID order,long revision,List<OrderItemInput> inputs){
        var byId=new HashMap<UUID,OrderItemInput>();inputs.forEach(i->byId.put(i.id(),i));
        var snapshots=new HashMap<UUID,RuleSnapshot>();
        jdbc.update("INSERT INTO exam_order_revision(tenant_id,order_id,revision,created_by) VALUES (?,?,?,?)",a.tenantId(),order,revision,a.id());
        for(var i:inputs){
            var snapshot=rule(a,latest(a,i.examItemId()));snapshots.put(i.id(),snapshot);
            jdbc.update("INSERT INTO exam_order_rule_binding VALUES (?,?,?,?,?,?)",a.tenantId(),order,revision,i.id(),i.examItemId(),snapshot.id());
        }
        for(var i:inputs){
            var needed=dependencies(a,snapshots.get(i.id()).id());
            var seen=new HashSet<UUID>();
            for(var key:i.prerequisiteItemIds()){
                var prerequisite=byId.get(key);if(prerequisite==null)throw new Conflict();
                Integer gap=needed.get(prerequisite.examItemId());
                // Exactly one concrete prerequisite per required exam type, including repeated exam items.
                if(gap==null || !seen.add(prerequisite.examItemId()))throw new Conflict();
                jdbc.update("INSERT INTO exam_order_dependency VALUES (?,?,?,?,?,?)",a.tenantId(),order,revision,i.id(),key,gap);
            }
            if(!seen.equals(needed.keySet()))throw new Conflict();
        }
        // Mixed published versions may form a cycle even when the current draft graph is acyclic.
        var remaining=new HashSet<>(byId.keySet());
        while(!remaining.isEmpty()){
            var ready=remaining.stream().filter(id->byId.get(id).prerequisiteItemIds().stream().noneMatch(remaining::contains)).toList();
            if(ready.isEmpty())throw new Conflict();remaining.removeAll(ready);
        }
    }
    private Map<UUID,Integer> dependencies(Actor a,UUID ref){
        var values=new HashMap<UUID,Integer>();
        jdbc.query("SELECT (d->>'prerequisite_exam_item_id')::uuid AS id,(d->>'min_gap_seconds')::int AS gap FROM exam_rule_snapshot s CROSS JOIN LATERAL jsonb_array_elements(payload->'dependencies') d WHERE s.tenant_id=? AND s.id=?",
            (r,n)->{values.put(r.getObject(1,UUID.class),r.getInt(2));return true;},a.tenantId(),ref);
        return values;
    }
    ExamOrder check(Actor a,UUID order,long expected,List<OrderRuleExpectation> expectations){
        var current=read(a,order,null);
        if(expected<1 || current.revision()!=expected || !current.currentRules())throw new Conflict();
        if(expectations==null || expectations.size()!=current.items().size())throw new IllegalArgumentException();
        var known=new HashMap<UUID,OrderRuleExpectation>();
        for(var e:expectations)if(e==null || e.itemId()==null || e.ruleRef()==null || e.ruleDigest()==null || known.putIfAbsent(e.itemId(),e)!=null)throw new IllegalArgumentException();
        for(var item:current.items()){
            var e=known.get(item.id());
            if(e==null || !e.ruleRef().equals(item.rule().id()) || !e.ruleDigest().equals(item.rule().digest()))throw new Conflict();
        }
        return current;
    }
    ResolvedResourceSelection resolve(Actor a,OrderItem item,UUID combination,List<ResourceSubstitution> changes,Instant start,List<ResourceVersion> versions){
        UUID ref=item.rule().id(),exam=item.examItemId();long v=item.rule().sourceVersion();
        var equipment=jdbc.query("SELECT (v->>'capability_code'),(v->>'quantity')::int FROM exam_rule_snapshot s CROSS JOIN LATERAL jsonb_array_elements(payload->'equipment') v WHERE tenant_id=? AND s.id=?",
            (r,n)->new EquipmentNeed(r.getString(1),r.getInt(2)),a.tenantId(),ref);
        var staff=jdbc.query("SELECT (v->>'kind'),(v->>'quantity')::int FROM exam_rule_snapshot s CROSS JOIN LATERAL jsonb_array_elements(payload->'staff') v WHERE tenant_id=? AND s.id=?",
            (r,n)->new StaffNeed(StaffResourceKind.valueOf(r.getString(1)),r.getInt(2)),a.tenantId(),ref);
        var offset=jdbc.query("SELECT v->>'resource_kind',(v->>'before_seconds')::int,(v->>'after_seconds')::int,COALESCE((v->>'buffer_seconds')::int,0) FROM exam_rule_snapshot s CROSS JOIN LATERAL jsonb_array_elements(payload->'offsets') v WHERE tenant_id=? AND s.id=?",
            (r,n)->new OccupationOffset(OccupationResourceKind.valueOf(r.getString(1)),r.getInt(2),r.getInt(3),r.getInt(4)),a.tenantId(),ref);
        var combos=jdbc.query("""
            SELECT (v->>'id')::uuid,
              ARRAY(SELECT jsonb_array_elements_text(v->'equipmentIds'))::uuid[],
              ARRAY(SELECT jsonb_array_elements_text(v->'staffResourceIds'))::uuid[],
              ARRAY(SELECT jsonb_array_elements_text(v->'roomIds'))::uuid[]
            FROM exam_rule_snapshot s CROSS JOIN LATERAL jsonb_array_elements(payload->'combinations') v WHERE tenant_id=? AND s.id=?
            """,(r,n)->new ResourceCombination(r.getObject(1,UUID.class),List.of((UUID[])r.getArray(2).getArray()),
                List.of((UUID[])r.getArray(3).getArray()),List.of((UUID[])r.getArray(4).getArray())),a.tenantId(),ref);
        var substitutions=jdbc.query("SELECT (v->>'combination_id')::uuid,v->>'resource_kind',(v->>'source_id')::uuid,(v->>'target_id')::uuid FROM exam_rule_snapshot s CROSS JOIN LATERAL jsonb_array_elements(payload->'substitutions') v WHERE tenant_id=? AND s.id=?",
            (r,n)->new ResourceSubstitution(r.getObject(1,UUID.class),CalendarResourceKind.valueOf(r.getString(2)),r.getObject(3,UUID.class),r.getObject(4,UUID.class)),a.tenantId(),ref);
        Integer duration=jdbc.queryForObject("SELECT (payload->'exam'->>'service_duration_seconds')::int FROM exam_rule_snapshot WHERE tenant_id=? AND id=?",Integer.class,a.tenantId(),ref);
        Integer rooms=jdbc.queryForObject("SELECT (payload->>'roomQuantity')::int FROM exam_rule_snapshot WHERE tenant_id=? AND id=?",Integer.class,a.tenantId(),ref);
        return new ResourcePolicySupport(service,jdbc).resolve(a,exam,new ExamResourcePolicy(exam,v,true,combos,substitutions),
            new ExamResourceRequirements(exam,v,true,rooms,equipment,staff),duration,new ExamOccupationOffsets(exam,v,true,offset),combination,changes,start,versions);
    }
}
