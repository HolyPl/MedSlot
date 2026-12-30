package com.medslot.domain.notification;

import com.medslot.domain.agent.AgentEventStreamModel.Cursor;
import com.medslot.domain.agent.AgentEventStreamModel.StreamProtocolException;
import java.util.*;

/** Bounded replay decisions shared by the two non-Agent solve streams. */
public final class SolveProgressModel {
    private SolveProgressModel() {}
    public enum Kind { BOOKING, RECOVERY }
    public enum Action { SNAPSHOT, RESET, EVENTS, WAIT, END }
    public record Decision(Action action,long next,boolean close) {}
    public static Long cursor(String raw,Kind kind,UUID stream) {
        if(raw==null)return null;
        if(!raw.startsWith(kind.name()+"/"))throw new StreamProtocolException(400,"INVALID_PROGRESS_CURSOR","Wrong stream kind");
        return Cursor.parse(raw.substring(kind.name().length()+1),stream).seq();
    }
    public static String id(Kind kind,UUID stream,long seq){return kind+"/"+new Cursor(stream,seq).format();}
    public static boolean terminal(String state){return !Set.of("SOLVING","VERIFYING","QUEUED","RUNNING").contains(state);}
    public static Decision plan(long head,long earliest,boolean terminal,Long cursor,List<Long> page) {
        if(head<1)throw new IllegalArgumentException("Invalid head");
        if(cursor==null)return new Decision(Action.SNAPSHOT,head,terminal);
        if(cursor>head)throw new StreamProtocolException(409,"CURSOR_AHEAD_OF_HEAD","Future progress cursor");
        if(cursor==head)return new Decision(terminal?Action.END:Action.WAIT,head,terminal);
        if(cursor<earliest-1 || head-cursor>512)return new Decision(Action.RESET,head,terminal);
        if(page.size()>64)throw new IllegalArgumentException("Unbounded progress page");
        if(page.size()!=Math.min(64L,head-cursor))return new Decision(Action.RESET,head,terminal);
        long expected=cursor+1;
        for(long seq:page)if(seq!=expected++ || seq>head)return new Decision(Action.RESET,head,terminal);
        if(page.isEmpty())return new Decision(Action.RESET,head,terminal);
        long next=page.getLast();return new Decision(Action.EVENTS,next,terminal&&next==head);
    }
}
