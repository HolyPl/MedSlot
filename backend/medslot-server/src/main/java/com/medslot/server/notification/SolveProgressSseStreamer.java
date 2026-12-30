package com.medslot.server.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.notification.SolveProgressModel;
import com.medslot.domain.notification.SolveProgressModel.*;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.notification.SolveProgressService;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import static com.medslot.infrastructure.notification.PatientNotificationService.NoticeException;

/** Same bounded permit/write-guard pattern as AgentRunSseStreamer; independent of Agent feature flags. */
public final class SolveProgressSseStreamer {
    private final SolveProgressService service;
    private final ObjectMapper json=new ObjectMapper().registerModule(new JavaTimeModule()).disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final Semaphore instances=new Semaphore(32),writes=new Semaphore(32);
    private final ConcurrentHashMap<String,Integer> principals=new ConcurrentHashMap<>();
    private final ThreadPoolExecutor loops=pool("solve-progress-loop"),guards=pool("solve-progress-write");
    public record Open(boolean noContent,SseEmitter emitter) {}
    public SolveProgressSseStreamer(SolveProgressService service){this.service=service;}
    private static ThreadPoolExecutor pool(String name) {
        var p=new ThreadPoolExecutor(4,32,30,TimeUnit.SECONDS,new SynchronousQueue<>(),r->{var t=new Thread(r,name);t.setDaemon(true);return t;});p.allowCoreThreadTimeOut(true);return p;
    }
    public int active(){return 32-instances.availablePermits();}
    public Open open(Actor actor,UUID tenant,Kind kind,UUID subject,UUID stream,String rawCursor) {
        Long cursor=SolveProgressModel.cursor(rawCursor,kind,stream);
        service.admitStream(actor,tenant,kind,subject,stream);
        if(!instances.tryAcquire())throw new NoticeException(429,"TOO_MANY_STREAMS");
        String key=tenant+":"+actor.id();var acquired=new AtomicBoolean();
        principals.compute(key,(k,n)->{int count=n==null?0:n;if(count>=2)return n;acquired.set(true);return count+1;});
        if(!acquired.get()){instances.release();throw new NoticeException(429,"TOO_MANY_STREAMS");}
        var emitter=new SseEmitter(122000L);var closed=new AtomicBoolean();
        Runnable release=()->{if(closed.compareAndSet(false,true)){principals.compute(key,(k,n)->n==null||n<=1?null:n-1);instances.release();}};
        try {
        var initial=service.page(actor,tenant,kind,subject,stream,cursor);
        var initialDecision=SolveProgressModel.plan(Long.parseLong(initial.snapshot().headSeq()),initial.earliest(),initial.snapshot().terminal(),cursor,initial.events().stream().map(e->Long.parseLong(e.seq())).toList());
        if(initialDecision.action()==Action.END){release.run();return new Open(true,null);}
        } catch(RuntimeException failure){release.run();throw failure;}
        emitter.onCompletion(release);emitter.onTimeout(()->{release.run();emitter.complete();});emitter.onError(e->release.run());
        try {loops.execute(()->loop(actor,tenant,kind,subject,stream,cursor,emitter,closed,release));}
        catch(RejectedExecutionException full){release.run();throw new NoticeException(429,"TOO_MANY_STREAMS");}
        return new Open(false,emitter);
    }
    private void loop(Actor actor,UUID tenant,Kind kind,UUID subject,UUID stream,Long initial,SseEmitter emitter,AtomicBoolean closed,Runnable release) {
        Long cursor=initial;long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(120),heartbeat=System.nanoTime();
        try {
            while(!closed.get()&&System.nanoTime()<until) {
                // This RR transaction is closed before any network write or wait.
                var page=service.page(actor,tenant,kind,subject,stream,cursor);var snapshot=page.snapshot();long head=Long.parseLong(snapshot.headSeq());
                var decision=SolveProgressModel.plan(head,page.earliest(),snapshot.terminal(),cursor,page.events().stream().map(e->Long.parseLong(e.seq())).toList());
                switch(decision.action()) {
                    case SNAPSHOT,RESET->{send(emitter,SseEmitter.event().id(SolveProgressModel.id(kind,stream,head)).name(decision.action()==Action.SNAPSHOT?"snapshot":"reset").data(json.writeValueAsString(snapshot)));cursor=head;heartbeat=System.nanoTime();}
                    case EVENTS->{
                        for(var event:page.events()) {
                            send(emitter,SseEmitter.event().id(SolveProgressModel.id(kind,stream,Long.parseLong(event.seq()))).name("progress").data(json.writeValueAsString(event)));
                            cursor=Long.parseLong(event.seq());
                        }
                        heartbeat=System.nanoTime();
                    }
                    case END->{emitter.complete();return;}
                    case WAIT->{
                        if(System.nanoTime()-heartbeat>=TimeUnit.SECONDS.toNanos(15)){send(emitter,SseEmitter.event().comment("keep-alive"));heartbeat=System.nanoTime();}
                        TimeUnit.MILLISECONDS.sleep(250);
                    }
                }
                if(decision.close()){emitter.complete();return;}
            }
            emitter.complete();
        } catch(Exception failedOrRevoked){try{emitter.complete();}catch(Exception ignored){}}
        finally {release.run();}
    }
    private void send(SseEmitter emitter,SseEmitter.SseEventBuilder event)throws Exception {
        if(!writes.tryAcquire(5,TimeUnit.SECONDS))throw new TimeoutException("bounded SSE writes exhausted");
        Future<?> future;
        try {future=guards.submit(()->{try{emitter.send(event);}catch(IOException failed){throw new CompletionException(failed);}finally{writes.release();}});}
        catch(RejectedExecutionException full){writes.release();throw full;}
        try{future.get(5,TimeUnit.SECONDS);}catch(TimeoutException slow){emitter.completeWithError(slow);future.cancel(true);throw slow;}
    }
    @PreDestroy public void close(){loops.shutdownNow();guards.shutdownNow();}
}
