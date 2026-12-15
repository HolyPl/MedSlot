package com.medslot.infrastructure.identity;

import java.time.*;
import java.util.*;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;

/** Configuration facts, never balances, bookings or an authorization supplied by the client. */
public final class ResourceConfiguration {
    private ResourceConfiguration(){}
    public enum WaitlistOrder { REGISTRATION_ORDER, AUTHORIZED_PRIORITY_THEN_REGISTRATION }
    public enum QuotaResourceKind { EQUIPMENT, ROOM, STAFF, CONSUMABLE }
    public enum BookingAction { BOOK, CANCEL, RESCHEDULE, RESCHEDULE_FROM, WAITLIST_NEW, WAITLIST_EXISTING }
    public record BookingRules(String zoneId,LocalDate firstDate,LocalDate lastDate,int minLeadSeconds,int maxLeadSeconds,
        boolean cancellationAllowed,int cancellationNoticeSeconds,boolean rescheduleAllowed,int rescheduleNoticeSeconds,
        boolean waitlistAllowed,boolean existingBookingWaitlistAllowed,int invitationTtlSeconds,int waitlistNoticeSeconds,WaitlistOrder waitlistOrder){}
    public record BookingPolicy(UUID examItemId,long version,boolean configured,BookingRules rules){}
    public record CapacityUnit(UUID id,int index){}
    public record ResourceCapacity(CalendarResourceKind resourceKind,UUID resourceId,long version,int unitCount,List<CapacityUnit> units){}
    public record ResourceUnitChoice(CalendarResourceKind resourceKind,UUID resourceId,UUID unitId){}
    public record Consumable(UUID id,UUID tenantId,UUID departmentId,String code,String name,String quantityUnit,int initialQuantity,long version){}
    public record ConsumableNeed(UUID consumableId,int quantity){}
    public record ExamConsumables(UUID examItemId,long version,List<ConsumableNeed> needs){}
    public record QuotaDefinition(UUID id,QuotaResourceKind resourceKind,UUID resourceId,LocalDate businessDate,String zoneId,
        int generalCapacity,int reservedCapacity,long totalCapacity,long version){}
    public record QuotaExpectation(UUID id,long expectedVersion){}
    public record BookingConfiguration(Instant validatedAt,BookingRules rules,List<ResourceUnitChoice> units,
        List<ConsumableNeed> consumables,List<QuotaDefinition> quotaDefinitions){}
}
