package com.medslot.domain.overload;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
class AdmissionAlgorithmsTest {
 @Test void rollingLeftOpenRightClosed(){var t=Instant.parse("2026-12-28T00:15:00Z");
  assertNull(AdmissionAlgorithms.cooldownUntil(t,List.of(t.minusSeconds(900),t,t)));
  assertEquals(t.plusSeconds(1),AdmissionAlgorithms.cooldownUntil(t,List.of(t.minusSeconds(899),t,t)));
  assertNull(AdmissionAlgorithms.cooldownUntil(t.plusSeconds(1),List.of(t.minusSeconds(899),t,t)));
  assertEquals(t.plusSeconds(900),AdmissionAlgorithms.cooldownUntil(t,List.of(t,t,t,t.plusSeconds(1))));
 }
 @Test void integerAtomicDebitAndClockRollback(){
  var a=AdmissionAlgorithms.debit(null,6,2,null,24,8,2,1000);assertTrue(a.allowed());assertEquals(4000,a.user().units());
  var b=AdmissionAlgorithms.debit(a.user(),6,2,new AdmissionAlgorithms.Bucket(0,1000),24,8,2,1000);
  assertEquals(250,b.waitMs());assertSame(a.user(),b.user());
  var c=AdmissionAlgorithms.debit(new AdmissionAlgorithms.Bucket(2000,1000),6,2,null,24,8,2,500);
  assertTrue(c.allowed());assertEquals(1000,c.user().lastMs());assertEquals(0,c.user().units());
  assertTrue(AdmissionAlgorithms.debit(c.user(),6,2,c.tenant(),24,8,2,2000).allowed());
  assertThrows(IllegalArgumentException.class,()->AdmissionAlgorithms.debit(null,1,2,null,24,8,2,0));
 }
}
