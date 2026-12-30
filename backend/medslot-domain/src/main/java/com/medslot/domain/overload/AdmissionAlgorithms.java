package com.medslot.domain.overload;

import java.time.Instant;
import java.util.Collection;

/** Pure F19 rules. Bucket values are milli-tokens; time is milliseconds. */
public final class AdmissionAlgorithms {
    private AdmissionAlgorithms() {}
    public static Instant cooldownUntil(Instant now, Collection<Instant> expiries) {
        return expiries.stream().filter(e -> e.isAfter(now.minusSeconds(900)) && !e.isAfter(now))
            .sorted(java.util.Comparator.reverseOrder()).skip(2).findFirst().map(e -> e.plusSeconds(900)).orElse(null);
    }
    public record Bucket(long units, long lastMs) {}
    public record Debit(Bucket user, Bucket tenant, long waitMs) { public boolean allowed() { return waitMs == 0; } }
    public static void validate(int capacity, int rate, int cost) {
        if(capacity < cost || cost < 1 || capacity > 1000000 || rate < 1 || rate > 1000000)
            throw new IllegalArgumentException("invalid bounded bucket configuration");
    }
    private static Bucket refill(Bucket b,int capacity,int rate,long now) {
        long full=1000L*capacity;
        if(b==null)return new Bucket(full,now);
        if(b.units()<0 || b.units()>full || b.lastMs()<0)throw new IllegalArgumentException("invalid bucket state");
        long elapsed=Math.min(Math.max(0,now-b.lastMs()),(full+rate-1)/rate);
        return new Bucket(Math.min(full,b.units()+elapsed*rate),Math.max(now,b.lastMs()));
    }
    public static Debit debit(Bucket user,int uc,int ur,Bucket tenant,int tc,int tr,int cost,long now) {
        validate(uc,ur,cost);validate(tc,tr,cost);
        Bucket u=refill(user,uc,ur,now),t=refill(tenant,tc,tr,now);
        long wait=Math.max((Math.max(0,1000L*cost-u.units())+ur-1)/ur,(Math.max(0,1000L*cost-t.units())+tr-1)/tr);
        if(wait>0)return new Debit(user,tenant,wait); // rejection never consumes either bucket
        return new Debit(new Bucket(u.units()-1000L*cost,u.lastMs()),new Bucket(t.units()-1000L*cost,t.lastMs()),0);
    }
}
