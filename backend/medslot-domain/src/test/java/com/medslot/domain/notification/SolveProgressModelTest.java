package com.medslot.domain.notification;

import java.util.*;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import static com.medslot.domain.notification.SolveProgressModel.*;
import static org.junit.jupiter.api.Assertions.*;

class SolveProgressModelTest {
    @Test void boundedReplayResetAndTerminal() {
        for(long gap:List.of(64L,65L,512L,513L)) {
            var page=LongStream.rangeClosed(2,Math.min(65,1+gap)).boxed().toList();
            var decision=plan(1+gap,1,true,1L,page);
            assertEquals(gap>512?Action.RESET:Action.EVENTS,decision.action());
            assertEquals(gap==64||gap>512,decision.close());
        }
        assertEquals(Action.SNAPSHOT,plan(5,1,false,null,List.of()).action());
        assertEquals(Action.RESET,plan(5,4,false,1L,List.of(4L,5L)).action());
        assertEquals(Action.RESET,plan(5,1,false,1L,List.of(2L,4L)).action());
        assertEquals(Action.RESET,plan(5,1,false,1L,List.of(2L)).action());
        assertEquals(Action.END,plan(5,1,true,5L,List.of()).action());
        assertEquals(Action.WAIT,plan(5,1,false,5L,List.of()).action());
        assertThrows(RuntimeException.class,()->plan(5,1,false,6L,List.of()));
    }
    @Test void cursorBindsKindStreamAndExactInt64() {
        UUID stream=UUID.randomUUID();
        assertEquals(Long.MAX_VALUE,cursor(id(Kind.BOOKING,stream,Long.MAX_VALUE),Kind.BOOKING,stream));
        for(String raw:List.of("RECOVERY/"+stream+"/1","BOOKING/"+UUID.randomUUID()+"/1","BOOKING/"+stream+"/-1","BOOKING/"+stream+"/9223372036854775808"))
            assertThrows(RuntimeException.class,()->cursor(raw,Kind.BOOKING,stream));
    }
}
