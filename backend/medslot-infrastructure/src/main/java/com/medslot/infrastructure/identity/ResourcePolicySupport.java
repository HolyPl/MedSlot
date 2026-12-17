package com.medslot.infrastructure.identity;

import com.medslot.infrastructure.identity.IdentityService.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** D-owned policy persistence and deterministic validation. Caller holds IdentityService's authority transaction. */
final class ResourcePolicySupport {
    private final IdentityService service;
    private final JdbcTemplate jdbc;
    ResourcePolicySupport(IdentityService service,JdbcTemplate jdbc){this.service=service;this.jdbc=jdbc;}
    private record Key(CalendarResourceKind kind,UUID id) {}
    private static List<UUID> ids(List<UUID> values){
        if(values==null || values.size()>100 || values.stream().anyMatch(Objects::isNull) ||
            new HashSet<>(values).size()!=values.size()) throw new IllegalArgumentException();
        return List.copyOf(values);
    }
    private List<UUID> members(Actor actor,UUID exam,UUID combination,String table){
        return jdbc.query("SELECT resource_id FROM "+table+" WHERE tenant_id=? AND exam_item_id=? AND combination_id=? ORDER BY resource_id",
            (rs,n)->rs.getObject(1,UUID.class),actor.tenantId(),exam,combination);
    }
    ExamResourcePolicy read(Actor actor,UUID exam){
        var item=service.examItem(actor,actor.tenantId(),exam);
        boolean configured=!jdbc.queryForList("SELECT exam_item_id FROM exam_resource_policy WHERE tenant_id=? AND exam_item_id=?",actor.tenantId(),exam).isEmpty();
        var combinations=new ArrayList<ResourceCombination>();
        var keys=jdbc.query("SELECT id FROM exam_resource_combination WHERE tenant_id=? AND exam_item_id=? ORDER BY id",
            (rs,n)->rs.getObject(1,UUID.class),actor.tenantId(),exam);
        for(var id:keys) combinations.add(new ResourceCombination(id,members(actor,exam,id,"exam_combination_equipment"),
            members(actor,exam,id,"exam_combination_staff"),members(actor,exam,id,"exam_combination_room")));
        var substitutions=jdbc.query("""
            SELECT combination_id,resource_kind,source_id,target_id FROM exam_policy_substitution
            WHERE tenant_id=? AND exam_item_id=? ORDER BY combination_id,resource_kind,source_id,target_id
            """,(rs,n)->new ResourceSubstitution(rs.getObject(1,UUID.class),CalendarResourceKind.valueOf(rs.getString(2)),
                rs.getObject(3,UUID.class),rs.getObject(4,UUID.class)),actor.tenantId(),exam);
        return new ExamResourcePolicy(exam,item.version(),configured,List.copyOf(combinations),List.copyOf(substitutions));
    }
    private void exists(Actor actor,CalendarResourceKind kind,UUID id){
        String table=switch(kind){case EQUIPMENT->"equipment";case STAFF->"staff_resource";case ROOM->"exam_room";};
        if(jdbc.queryForList("SELECT id FROM "+table+" WHERE tenant_id=? AND id=?",actor.tenantId(),id).isEmpty()) throw new NotFound();
    }
    private <T> List<T> query(String sql,org.springframework.jdbc.core.RowMapper<T> mapper,Object... args){
        return jdbc.query(connection->{
            var statement=connection.prepareStatement(sql);
            for(int i=0;i<args.length;i++){
                if(args[i] instanceof Collection<?> values) statement.setArray(i+1,connection.createArrayOf("uuid",values.toArray()));
                else statement.setObject(i+1,args[i]);
            }
            return statement;
        },mapper);
    }
    private void validate(Actor actor,UUID exam,ResourceCombination combination){
        validate(actor,exam,combination,service.examResourceRequirements(actor,actor.tenantId(),exam));
    }
    void validate(Actor actor,UUID exam,ResourceCombination combination,ExamResourceRequirements need){
        var equipment=ids(combination.equipmentIds());var staff=ids(combination.staffResourceIds());var rooms=ids(combination.roomIds());
        if(equipment.size()+staff.size()+rooms.size()>100) throw new IllegalArgumentException();
        if(!need.configured() || rooms.size()!=need.roomQuantity()) throw new Conflict();
        long equipmentCount=need.equipment().stream().mapToLong(EquipmentNeed::quantity).sum();
        if(equipmentCount!=equipment.size()) throw new Conflict();
        var byDevice=new HashMap<UUID,Set<String>>();
        if(!equipment.isEmpty()) query("""
            SELECT e.id,c.code FROM equipment e LEFT JOIN equipment_capability c ON (c.tenant_id,c.equipment_id)=(e.tenant_id,e.id)
            WHERE e.tenant_id=? AND e.id=ANY(?)
            """,(rs,n)->{
                var codes=byDevice.computeIfAbsent(rs.getObject(1,UUID.class),k->new HashSet<>());
                if(rs.getString(2)!=null) codes.add(rs.getString(2));return true;
            },actor.tenantId(),equipment);
        if(byDevice.size()!=equipment.size()) throw new NotFound();
        var staffRows=query("""
            SELECT r.id,r.kind,EXISTS(SELECT 1 FROM staff_exam_qualification q
                WHERE q.tenant_id=r.tenant_id AND q.resource_id=r.id AND q.exam_item_id=?) AS qualified
            FROM staff_resource r WHERE r.tenant_id=? AND r.id=ANY(?)
            """,(rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getString("kind"),rs.getBoolean("qualified")},exam,actor.tenantId(),staff);
        if(staffRows.size()!=staff.size()) throw new NotFound();
        var roomRows=query("""
            SELECT r.id,EXISTS(SELECT 1 FROM room_exam_item q WHERE q.tenant_id=r.tenant_id AND q.room_id=r.id AND q.exam_item_id=?) AS supported
            FROM exam_room r WHERE r.tenant_id=? AND r.id=ANY(?)
            """,(rs,n)->new Object[]{rs.getObject(1,UUID.class),rs.getBoolean("supported")},exam,actor.tenantId(),rooms);
        if(roomRows.size()!=rooms.size()) throw new NotFound();
        var operatedByStaff=new HashMap<UUID,Set<UUID>>();
        if(!staff.isEmpty() && !equipment.isEmpty()) query("""
            SELECT resource_id,equipment_id FROM staff_equipment_qualification
            WHERE tenant_id=? AND resource_id=ANY(?) AND equipment_id=ANY(?)
            """,(rs,n)->operatedByStaff.computeIfAbsent(rs.getObject(1,UUID.class),k->new HashSet<>()).add(rs.getObject(2,UUID.class)),
            actor.tenantId(),staff,equipment);
        var compatibleByRoom=new HashMap<UUID,Set<UUID>>();
        if(!rooms.isEmpty() && !equipment.isEmpty()) query("""
            SELECT room_id,equipment_id FROM room_equipment
            WHERE tenant_id=? AND room_id=ANY(?) AND equipment_id=ANY(?)
            """,(rs,n)->compatibleByRoom.computeIfAbsent(rs.getObject(1,UUID.class),k->new HashSet<>()).add(rs.getObject(2,UUID.class)),
            actor.tenantId(),rooms,equipment);
        var requirements=new com.medslot.infrastructure.availability.CombinationLegality.Requirements(
            need.roomQuantity(),
            need.equipment().stream().map(n->new com.medslot.infrastructure.availability.CombinationLegality.EquipmentNeed(n.capabilityCode(),n.quantity())).toList(),
            need.staff().stream().map(n->new com.medslot.infrastructure.availability.CombinationLegality.StaffNeed(n.kind().name(),n.quantity())).toList());
        var equipmentFacts=new HashMap<UUID,com.medslot.infrastructure.availability.CombinationLegality.EquipmentFact>();
        for(var id:equipment) equipmentFacts.put(id,new com.medslot.infrastructure.availability.CombinationLegality.EquipmentFact(byDevice.get(id)));
        var staffFacts=new HashMap<UUID,com.medslot.infrastructure.availability.CombinationLegality.StaffFact>();
        for(var row:staffRows){
            var id=(UUID)row[0];
            staffFacts.put(id,new com.medslot.infrastructure.availability.CombinationLegality.StaffFact((String)row[1],
                Boolean.TRUE.equals(row[2]),operatedByStaff.getOrDefault(id,Set.of())));
        }
        var roomFacts=new HashMap<UUID,com.medslot.infrastructure.availability.CombinationLegality.RoomFact>();
        for(var row:roomRows){
            var id=(UUID)row[0];
            roomFacts.put(id,new com.medslot.infrastructure.availability.CombinationLegality.RoomFact(Boolean.TRUE.equals(row[1]),
                compatibleByRoom.getOrDefault(id,Set.of())));
        }
        if(!com.medslot.infrastructure.availability.CombinationLegality.legal(requirements,
            new com.medslot.infrastructure.availability.CombinationLegality.SelectedResources(equipment,staff,rooms),
            new com.medslot.infrastructure.availability.CombinationLegality.Facts(equipmentFacts,staffFacts,roomFacts))) throw new Conflict();
    }
    private static ResourceCombination apply(ResourceCombination base,List<ResourceSubstitution> changes){
        try {
            return com.medslot.infrastructure.availability.CombinationLegality.applySubstitutions(base,changes);
        } catch (com.medslot.infrastructure.availability.CombinationLegality.DuplicatePhysicalUnit duplicate) {
            throw new Conflict();
        }
    }
    void validatePublication(Actor actor,UUID exam,ExamResourcePolicy policy,ExamResourceRequirements need){
        for(var combination:policy.combinations()){
            validate(actor,exam,combination,need);
            for(var change:policy.substitutions())if(change.combinationId().equals(combination.id()))
                validate(actor,exam,apply(combination,List.of(change)),need);
        }
    }
    ExamResourcePolicy replace(Actor actor,UUID exam,long version,List<ResourceCombination> combinations,List<ResourceSubstitution> substitutions){
        if(version<1 || combinations==null || substitutions==null || combinations.size()>100 || substitutions.size()>100) throw new IllegalArgumentException();
        service.examItem(actor,actor.tenantId(),exam);
        var byId=new HashMap<UUID,ResourceCombination>();
        for(var c:combinations){
            if(c==null || c.id()==null || byId.putIfAbsent(c.id(),c)!=null) throw new IllegalArgumentException();
            validate(actor,exam,c);
        }
        var unique=new HashSet<ResourceSubstitution>();
        for(var s:substitutions){
            if(s==null || !unique.add(s) || !byId.containsKey(s.combinationId()) || s.resourceKind()==null ||
                s.resourceKind()==CalendarResourceKind.ROOM || s.targetId()==null) throw new IllegalArgumentException();
            exists(actor,s.resourceKind(),s.targetId());
            validate(actor,exam,apply(byId.get(s.combinationId()),List.of(s)));
        }
        if(jdbc.update("UPDATE exam_item SET version=version+1 WHERE tenant_id=? AND id=? AND version=?",actor.tenantId(),exam,version)!=1) throw new Conflict();
        jdbc.update("INSERT INTO exam_resource_policy VALUES (?,?) ON CONFLICT DO NOTHING",actor.tenantId(),exam);
        jdbc.update("DELETE FROM exam_resource_combination WHERE tenant_id=? AND exam_item_id=?",actor.tenantId(),exam);
        for(var c:combinations){
            jdbc.update("INSERT INTO exam_resource_combination VALUES (?,?,?)",actor.tenantId(),exam,c.id());
            insertMembers(actor,exam,c.id(),"exam_combination_equipment",c.equipmentIds());
            insertMembers(actor,exam,c.id(),"exam_combination_staff",c.staffResourceIds());
            insertMembers(actor,exam,c.id(),"exam_combination_room",c.roomIds());
        }
        for(var s:substitutions) jdbc.update("""
            INSERT INTO exam_policy_substitution(tenant_id,exam_item_id,combination_id,resource_kind,source_id,target_id)
            VALUES (?,?,?,?,?,?)
            """,actor.tenantId(),exam,s.combinationId(),s.resourceKind().name(),s.sourceId(),s.targetId());
        return read(actor,exam);
    }
    private void insertMembers(Actor actor,UUID exam,UUID combination,String table,List<UUID> resources){
        for(var id:resources) jdbc.update("INSERT INTO "+table+" VALUES (?,?,?,?)",actor.tenantId(),exam,combination,id);
    }
    ResolvedResourceSelection resolve(Actor actor,UUID exam,long version,UUID combinationId,List<ResourceSubstitution> changes,
        Instant start,List<ResourceVersion> versions){
        if(version<1 || combinationId==null || changes==null || changes.size()>100 || start==null || versions==null || versions.size()>100) throw new IllegalArgumentException();
        var policy=read(actor,exam);
        if(policy.version()!=version) throw new Conflict();
        return resolve(actor,exam,policy,service.examResourceRequirements(actor,actor.tenantId(),exam),
            service.examItemDuration(actor,actor.tenantId(),exam).serviceDurationSeconds(),
            service.examOccupationOffsets(actor,actor.tenantId(),exam),combinationId,changes,start,versions);
    }
    ResolvedResourceSelection resolve(Actor actor,UUID exam,ExamResourcePolicy policy,ExamResourceRequirements need,
        Integer duration,ExamOccupationOffsets offsets,UUID combinationId,List<ResourceSubstitution> changes,
        Instant start,List<ResourceVersion> versions){
        if(combinationId==null || changes==null || changes.size()>100 || start==null || versions==null || versions.size()>100) throw new IllegalArgumentException();
        var base=policy.combinations().stream().filter(c->c.id().equals(combinationId)).findFirst().orElseThrow(NotFound::new);
        if(!policy.substitutions().containsAll(changes)) throw new Conflict();
        var selected=apply(base,changes);
        validate(actor,exam,selected,need);
        if(duration==null || !offsets.configured()) throw new Conflict();
        var known=new HashMap<Key,Long>();
        for(var v:versions) if(v==null || v.resourceKind()==null || v.resourceId()==null || v.expectedVersion()<1 ||
            known.putIfAbsent(new Key(v.resourceKind(),v.resourceId()),v.expectedVersion())!=null) throw new IllegalArgumentException();
        var resources=new ArrayList<AllocationResource>();CalendarWindow patient=null;
        Instant end=start.plusSeconds(duration);
        for(var offset:offsets.offsets()){
            Instant from=start.minusSeconds(offset.beforeSeconds()),until=end.plusSeconds(offset.plannedAfterSeconds());
            if(offset.resourceKind()==OccupationResourceKind.PATIENT){patient=new CalendarWindow(from,until);continue;}
            CalendarResourceKind kind=switch(offset.resourceKind()){case EQUIPMENT->CalendarResourceKind.EQUIPMENT;case STAFF->CalendarResourceKind.STAFF;case ROOM->CalendarResourceKind.ROOM;default->throw new IllegalStateException();};
            var ids=switch(kind){case EQUIPMENT->selected.equipmentIds();case STAFF->selected.staffResourceIds();case ROOM->selected.roomIds();};
            for(var id:ids){
                Long expected=known.remove(new Key(kind,id));
                if(expected==null) throw new IllegalArgumentException();
                resources.add(new AllocationResource(kind,id,expected,from,until));
            }
        }
        if(!known.isEmpty() || patient==null) throw new IllegalArgumentException();
        return new ResolvedResourceSelection(exam,combinationId,start,end,patient,List.copyOf(resources));
    }
}
