package com.medslot.infrastructure.identity;

import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.*;

/** Caller owns the authority transaction and tenant lock. Fixed definitions do not write usage counters. */
final class BookingResourceSupport {
    private final IdentityService service;private final JdbcTemplate jdbc;
    BookingResourceSupport(IdentityService service,JdbcTemplate jdbc){this.service=service;this.jdbc=jdbc;}
    static void zone(String zone){if(zone==null || !ZoneId.getAvailableZoneIds().contains(zone))throw new IllegalArgumentException();}
    private static final RowMapper<BookingRules> RULES=(r,n)->new BookingRules(r.getString("zone_id"),r.getObject("first_date",LocalDate.class),r.getObject("last_date",LocalDate.class),
        r.getInt("min_lead_seconds"),r.getInt("max_lead_seconds"),r.getBoolean("cancellation_allowed"),r.getInt("cancellation_notice_seconds"),
        r.getBoolean("reschedule_allowed"),r.getInt("reschedule_notice_seconds"),r.getBoolean("waitlist_allowed"),r.getBoolean("existing_booking_waitlist_allowed"),
        r.getInt("invitation_ttl_seconds"),r.getInt("waitlist_notice_seconds"),WaitlistOrder.valueOf(r.getString("waitlist_order")));
    BookingPolicy policy(Actor a,UUID exam){
        var item=service.examItem(a,a.tenantId(),exam);
        var rows=jdbc.query("SELECT * FROM exam_booking_policy WHERE tenant_id=? AND exam_item_id=?",RULES,a.tenantId(),exam);
        return new BookingPolicy(exam,item.version(),!rows.isEmpty(),rows.isEmpty()?null:rows.getFirst());
    }
    BookingPolicy replace(Actor a,UUID exam,long version,BookingRules r){
        if(r==null || version<1 || r.firstDate()==null || r.lastDate()==null || r.lastDate().isBefore(r.firstDate()) ||
            r.firstDate().getYear()<1900 || r.lastDate().getYear()>9999 || r.minLeadSeconds()<0 || r.maxLeadSeconds()<r.minLeadSeconds() ||
            r.cancellationNoticeSeconds()<0 || r.rescheduleNoticeSeconds()<0 || r.invitationTtlSeconds()<1 || r.waitlistNoticeSeconds()<0 || r.waitlistOrder()==null)throw new IllegalArgumentException();
        zone(r.zoneId());service.examItem(a,a.tenantId(),exam);
        if(jdbc.update("UPDATE exam_item SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",a.tenantId(),exam,version)!=1)throw new Conflict();
        jdbc.update("""
            INSERT INTO exam_booking_policy VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(tenant_id,exam_item_id) DO UPDATE SET zone_id=excluded.zone_id,first_date=excluded.first_date,last_date=excluded.last_date,
              min_lead_seconds=excluded.min_lead_seconds,max_lead_seconds=excluded.max_lead_seconds,cancellation_allowed=excluded.cancellation_allowed,
              cancellation_notice_seconds=excluded.cancellation_notice_seconds,reschedule_allowed=excluded.reschedule_allowed,reschedule_notice_seconds=excluded.reschedule_notice_seconds,
              waitlist_allowed=excluded.waitlist_allowed,existing_booking_waitlist_allowed=excluded.existing_booking_waitlist_allowed,
              invitation_ttl_seconds=excluded.invitation_ttl_seconds,waitlist_notice_seconds=excluded.waitlist_notice_seconds,waitlist_order=excluded.waitlist_order
            """,a.tenantId(),exam,r.zoneId(),r.firstDate(),r.lastDate(),r.minLeadSeconds(),r.maxLeadSeconds(),r.cancellationAllowed(),r.cancellationNoticeSeconds(),
            r.rescheduleAllowed(),r.rescheduleNoticeSeconds(),r.waitlistAllowed(),r.existingBookingWaitlistAllowed(),r.invitationTtlSeconds(),r.waitlistNoticeSeconds(),r.waitlistOrder().name());
        return policy(a,exam);
    }
    ResourceCapacity capacity(Actor a,CalendarResourceKind kind,UUID id,long version){
        var units=jdbc.query("SELECT id,unit_index FROM resource_capacity_unit WHERE tenant_id=? AND resource_kind=? AND resource_id=? ORDER BY unit_index",
            (r,n)->new CapacityUnit(r.getObject(1,UUID.class),r.getInt(2)),a.tenantId(),kind.name(),id);
        if(units.isEmpty())throw new NotFound();return new ResourceCapacity(kind,id,version,units.size(),List.copyOf(units));
    }
    void increaseCapacity(Actor a,CalendarResourceKind kind,UUID id,int count,long current){
        if(count<1 || count>100 || kind==CalendarResourceKind.STAFF && count!=1)throw new IllegalArgumentException();
        var old=capacity(a,kind,id,current);if(count<old.unitCount())throw new Conflict();
        for(int i=old.unitCount()+1;i<=count;i++)jdbc.update("INSERT INTO resource_capacity_unit(tenant_id,resource_kind,resource_id,id,unit_index) VALUES (?,?,?,?,?)",a.tenantId(),kind.name(),id,UUID.randomUUID(),i);
    }
    private static final RowMapper<Consumable> CONSUMABLE=(r,n)->new Consumable(r.getObject("id",UUID.class),r.getObject("tenant_id",UUID.class),
        r.getObject("department_id",UUID.class),r.getString("code"),r.getString("name"),r.getString("quantity_unit"),r.getInt("initial_quantity"),r.getLong("version"));
    Consumable consumable(Actor a,UUID id){
        var rows=jdbc.query("SELECT * FROM consumable_resource WHERE tenant_id=? AND id=?",CONSUMABLE,a.tenantId(),id);
        if(rows.isEmpty())throw new NotFound();return rows.getFirst();
    }
    Consumable create(Actor a,UUID id,UUID department,String code,String name,String unit,int quantity){
        if(id==null || code==null || !code.matches("[a-z][a-z0-9-]{1,31}$") || name==null || name.isBlank() || name.length()>120 || unit==null || unit.isBlank() || unit.length()>32 || quantity<0)throw new IllegalArgumentException();
        service.department(a,a.tenantId(),department);
        var inserted=jdbc.query("INSERT INTO consumable_resource(tenant_id,id,department_id,code,name,quantity_unit,initial_quantity) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING RETURNING *",CONSUMABLE,a.tenantId(),id,department,code,name.trim(),unit.trim(),quantity);
        if(inserted.isEmpty())throw new Conflict();return inserted.getFirst();
    }
    ExamConsumables consumables(Actor a,UUID exam){
        var item=service.examItem(a,a.tenantId(),exam);
        var needs=jdbc.query("SELECT consumable_id,quantity FROM exam_consumable_need WHERE tenant_id=? AND exam_item_id=? ORDER BY consumable_id",
            (r,n)->new ConsumableNeed(r.getObject(1,UUID.class),r.getInt(2)),a.tenantId(),exam);
        return new ExamConsumables(exam,item.version(),List.copyOf(needs));
    }
    ExamConsumables replaceConsumables(Actor a,UUID exam,long version,List<ConsumableNeed> needs){
        if(version<1 || needs==null || needs.size()>100)throw new IllegalArgumentException();
        var seen=new HashSet<UUID>();for(var need:needs){if(need==null || need.consumableId()==null || need.quantity()<1 || need.quantity()>1000000000 || !seen.add(need.consumableId()))throw new IllegalArgumentException();consumable(a,need.consumableId());}
        service.examItem(a,a.tenantId(),exam);
        if(jdbc.update("UPDATE exam_item SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",a.tenantId(),exam,version)!=1)throw new Conflict();
        jdbc.update("DELETE FROM exam_consumable_need WHERE tenant_id=? AND exam_item_id=?",a.tenantId(),exam);
        for(var n:needs)jdbc.update("INSERT INTO exam_consumable_need VALUES (?,?,?,?)",a.tenantId(),exam,n.consumableId(),n.quantity());
        return consumables(a,exam);
    }
    private static final RowMapper<QuotaDefinition> QUOTA=(r,n)->new QuotaDefinition(r.getObject("id",UUID.class),QuotaResourceKind.valueOf(r.getString("resource_kind")),r.getObject("resource_id",UUID.class),
        r.getObject("business_date",LocalDate.class),r.getString("zone_id"),r.getInt("general_capacity"),r.getInt("reserved_capacity"),
        (long)r.getInt("general_capacity")+r.getInt("reserved_capacity"),r.getLong("version"));
    QuotaDefinition quota(Actor a,QuotaResourceKind kind,UUID resource,LocalDate day){
        var rows=jdbc.query("SELECT * FROM resource_quota_bucket WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND business_date=?",QUOTA,a.tenantId(),kind.name(),resource,day);
        if(rows.isEmpty())throw new NotFound();return rows.getFirst();
    }
    QuotaDefinition putQuota(Actor a,QuotaResourceKind kind,UUID resource,LocalDate day,String zone,int general,int reserved,long expected){
        zone(zone);if(day==null || day.getYear()<1900 || day.getYear()>9999 || general<0 || general>1000000000 || reserved<0 || reserved>1000000000 || expected<0)throw new IllegalArgumentException();
        if(kind==QuotaResourceKind.CONSUMABLE)consumable(a,resource);
        var rows=jdbc.query("SELECT * FROM resource_quota_bucket WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND business_date=? FOR UPDATE",QUOTA,a.tenantId(),kind.name(),resource,day);
        if(rows.isEmpty()){
            if(expected!=0)throw new Conflict();
            jdbc.update("INSERT INTO resource_quota_bucket(tenant_id,id,resource_kind,resource_id,business_date,zone_id,general_capacity,reserved_capacity) VALUES (?,?,?,?,?,?,?,?)",a.tenantId(),UUID.randomUUID(),kind.name(),resource,day,zone,general,reserved);
        }else{
            var old=rows.getFirst();if(old.version()!=expected || !old.zoneId().equals(zone) || general<old.generalCapacity() || reserved<old.reservedCapacity())throw new Conflict();
            jdbc.update("UPDATE resource_quota_bucket SET general_capacity=?,reserved_capacity=?,version=version+1 WHERE tenant_id=? AND id=?",general,reserved,a.tenantId(),old.id());
        }
        return quota(a,kind,resource,day);
    }
    BookingRules frozenRules(Actor a,UUID ref){
        var values=jdbc.query("SELECT (jsonb_populate_record(NULL::exam_booking_policy,payload->'bookingPolicy')).* FROM exam_rule_snapshot WHERE tenant_id=? AND id=? AND payload->'bookingPolicy' IS NOT NULL AND payload->'bookingPolicy'<>'null'::jsonb",RULES,a.tenantId(),ref);
        if(values.isEmpty())throw new Conflict();return values.getFirst();
    }
    List<ConsumableNeed> frozenConsumables(Actor a,UUID ref){
        return jdbc.query("SELECT (n->>'consumable_id')::uuid,(n->>'quantity')::int FROM exam_rule_snapshot CROSS JOIN LATERAL jsonb_array_elements(COALESCE(payload->'consumableNeeds','[]'::jsonb)) n WHERE tenant_id=? AND id=?",
            (r,n)->new ConsumableNeed(r.getObject(1,UUID.class),r.getInt(2)),a.tenantId(),ref);
    }
    static void validateAction(BookingRules rules,BookingAction action,Instant start,Instant now){
        if(action==null || start==null || start.getNano()%1000!=0)throw new IllegalArgumentException();
        var day=start.atZone(ZoneId.of(rules.zoneId())).toLocalDate();
        switch(action){
            case BOOK,RESCHEDULE->{
                if(day.isBefore(rules.firstDate()) || day.isAfter(rules.lastDate()) || start.isBefore(now.plusSeconds(rules.minLeadSeconds())) || start.isAfter(now.plusSeconds(rules.maxLeadSeconds())))throw new Conflict();
                // RESCHEDULE new slot uses BOOK rules. The original appointment's cutoff must also be checked with CANCEL/RESCHEDULE by A.
            }
            case CANCEL->{if(!rules.cancellationAllowed() || start.isBefore(now.plusSeconds(rules.cancellationNoticeSeconds())))throw new Conflict();}
            case RESCHEDULE_FROM->{if(!rules.rescheduleAllowed() || start.isBefore(now.plusSeconds(rules.rescheduleNoticeSeconds())))throw new Conflict();}
            case WAITLIST_NEW,WAITLIST_EXISTING->{if(!rules.waitlistAllowed() || action==BookingAction.WAITLIST_EXISTING && !rules.existingBookingWaitlistAllowed() || day.isBefore(rules.firstDate()) || day.isAfter(rules.lastDate()) || start.isBefore(now.plusSeconds(rules.waitlistNoticeSeconds())))throw new Conflict();}
        }
        if(action==BookingAction.RESCHEDULE && !rules.rescheduleAllowed())throw new Conflict();
    }
    void checkUnits(Actor a,ResolvedResourceSelection selection,List<ResourceUnitChoice> units){
        if(units==null || units.size()!=selection.resources().size())throw new IllegalArgumentException();
        var selected=new HashSet<String>();
        for(var u:units){if(u==null || u.resourceKind()==null || u.resourceId()==null || u.unitId()==null || !selected.add(u.resourceKind()+"/"+u.resourceId()))throw new IllegalArgumentException();
            if(selection.resources().stream().noneMatch(r->r.resourceKind()==u.resourceKind() && r.resourceId().equals(u.resourceId())))throw new Conflict();
            if(jdbc.queryForList("SELECT id FROM resource_capacity_unit WHERE tenant_id=? AND resource_kind=? AND resource_id=? AND id=?",a.tenantId(),u.resourceKind().name(),u.resourceId(),u.unitId()).isEmpty())throw new Conflict();}
    }
    List<QuotaDefinition> checkQuotas(Actor a,ResolvedResourceSelection selection,List<ConsumableNeed> needs,List<QuotaExpectation> expectations,ZoneId zone){
        if(expectations==null || expectations.size()>200)throw new IllegalArgumentException();
        var required=new HashSet<String>();
        for(var r:selection.resources())required.add(r.resourceKind()+"/"+r.resourceId());
        for(var n:needs)required.add("CONSUMABLE/"+n.consumableId());
        if(expectations.size()!=required.size())throw new Conflict();
        var result=new ArrayList<QuotaDefinition>();var seen=new HashSet<UUID>();
        if(expectations.stream().anyMatch(e->e==null || e.id()==null))throw new IllegalArgumentException();
        for(var e:expectations.stream().sorted(Comparator.comparing(QuotaExpectation::id)).toList()){
            if(e==null || e.id()==null || e.expectedVersion()<1 || !seen.add(e.id()))throw new IllegalArgumentException();
            var rows=jdbc.query("SELECT * FROM resource_quota_bucket WHERE tenant_id=? AND id=? FOR UPDATE",QUOTA,a.tenantId(),e.id());
            if(rows.isEmpty())throw new NotFound();var q=rows.getFirst();
            if(q.version()!=e.expectedVersion() || !q.zoneId().equals(zone.getId()) || !q.businessDate().equals(selection.serviceStart().atZone(zone).toLocalDate()) || !required.remove(q.resourceKind()+"/"+q.resourceId()))throw new Conflict();
            result.add(q);
        }
        if(!required.isEmpty())throw new Conflict();return List.copyOf(result);
    }
}
