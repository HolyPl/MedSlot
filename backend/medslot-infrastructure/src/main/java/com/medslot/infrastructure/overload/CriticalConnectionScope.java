package com.medslot.infrastructure.overload;

/** Internal, synchronous capability; never inherited by executors. */
public final class CriticalConnectionScope implements AutoCloseable {
 private static final ThreadLocal<Integer> DEPTH=ThreadLocal.withInitial(()->0);
 private final int previous; private boolean closed;
 private CriticalConnectionScope(){previous=DEPTH.get();DEPTH.set(previous+1);}
 public static CriticalConnectionScope open(){return new CriticalConnectionScope();}
 public static boolean active(){return DEPTH.get()>0;}
 public void close(){if(!closed){closed=true;if(previous==0)DEPTH.remove();else DEPTH.set(previous);}}
}
