package com.medslot.infrastructure.identity;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Deterministic calendar/cutoff examples; actual authority and database clock are covered by BookingResourceIT. */
class BookingPolicyBoundaryTest {
    BookingRules rules(String zone,LocalDate day){return new BookingRules(zone,day,day,60,120,true,30,true,90,true,false,600,60,WaitlistOrder.REGISTRATION_ORDER);}
    @Test void exactAdvanceAndCutoffBoundaries(){
        Instant now=Instant.parse("2026-12-13T09:00:00Z");var r=rules("UTC",LocalDate.parse("2026-12-13"));
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(r,BookingAction.BOOK,now.plusSeconds(60),now));
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(r,BookingAction.BOOK,now.plusSeconds(120),now));
        assertThrows(IdentityService.Conflict.class,()->BookingResourceSupport.validateAction(r,BookingAction.BOOK,now.plusSeconds(60).minusNanos(1000),now));
        assertThrows(IdentityService.Conflict.class,()->BookingResourceSupport.validateAction(r,BookingAction.BOOK,now.plusSeconds(120).plusNanos(1000),now));
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(r,BookingAction.CANCEL,now.plusSeconds(30),now));
        assertThrows(IdentityService.Conflict.class,()->BookingResourceSupport.validateAction(r,BookingAction.RESCHEDULE_FROM,now.plusSeconds(89),now));
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(r,BookingAction.RESCHEDULE_FROM,now.plusSeconds(90),now));
    }
    @Test void dateUsesConfiguredZoneAndDstInstantsRemainDistinct(){
        Instant now=Instant.parse("2026-12-13T10:29:00Z"),start=now.plusSeconds(60);
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(rules("Pacific/Kiritimati",LocalDate.parse("2026-12-14")),BookingAction.BOOK,start,now));
        assertThrows(IdentityService.Conflict.class,()->BookingResourceSupport.validateAction(rules("UTC",LocalDate.parse("2026-12-14")),BookingAction.BOOK,start,now));
        var dst=new BookingRules("America/New_York",LocalDate.parse("2026-11-01"),LocalDate.parse("2026-11-01"),0,7200,true,0,true,0,true,true,600,0,WaitlistOrder.REGISTRATION_ORDER);
        var instant=Instant.parse("2026-11-01T05:00:00Z");
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(dst,BookingAction.BOOK,Instant.parse("2026-11-01T05:30:00Z"),instant));
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(dst,BookingAction.BOOK,Instant.parse("2026-11-01T06:30:00Z"),instant));
    }
    @Test void explicitWaitlistEligibilityIsNotPatientPriority(){
        var now=Instant.parse("2026-12-13T09:00:00Z");var r=rules("UTC",LocalDate.parse("2026-12-13"));
        assertDoesNotThrow(()->BookingResourceSupport.validateAction(r,BookingAction.WAITLIST_NEW,now.plusSeconds(60),now));
        assertThrows(IdentityService.Conflict.class,()->BookingResourceSupport.validateAction(r,BookingAction.WAITLIST_EXISTING,now.plusSeconds(60),now));
    }
}
