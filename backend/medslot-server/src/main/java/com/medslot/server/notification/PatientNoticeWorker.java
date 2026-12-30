package com.medslot.server.notification;

import com.medslot.infrastructure.notification.NotificationMqPipeline;
import com.medslot.infrastructure.notification.PatientNotificationService;
import com.rabbitmq.client.*;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/** Two bounded lanes: broker wakeups and independent authoritative PG compensation. */
public final class PatientNoticeWorker implements SmartLifecycle {
    private static final Logger LOG=LoggerFactory.getLogger(PatientNoticeWorker.class);
    private final PatientNotificationService service;
    private final NotificationMqPipeline pipeline;
    private final ConnectionFactory factory;
    private final String owner="notice-"+UUID.randomUUID();
    private final AtomicLong mqClaims=new AtomicLong(),pgClaims=new AtomicLong();
    private volatile boolean running,pgEnabled=true,mqEnabled=true;
    private ScheduledExecutorService lanes;
    private Connection connection;
    private Channel channel;
    public PatientNoticeWorker(PatientNotificationService service,NotificationMqPipeline pipeline,ConnectionFactory factory) {
        this.service=service;this.pipeline=pipeline;this.factory=factory;
    }
    @Override public synchronized void start() {
        if(running)return;running=true;
        lanes=Executors.newScheduledThreadPool(2,r->{Thread t=new Thread(r,"patient-notice");t.setDaemon(true);return t;});
        lanes.scheduleWithFixedDelay(this::pgTick,2000,2000,TimeUnit.MILLISECONDS);
        lanes.scheduleWithFixedDelay(this::mqTick,500,500,TimeUnit.MILLISECONDS);
        LOG.info("Patient notice lifecycle started; durable queue={}, PG compensation=2s",pipeline.queue());
    }
    private void pgTick(){if(!running||!pgEnabled)return;try{pgClaims.addAndGet(service.drain(owner+"-pg"));}catch(Exception e){LOG.warn("Patient notice PG round deferred: {}",e.getClass().getSimpleName());}}
    private synchronized void mqTick() {
        if(!running||!mqEnabled)return;
        try {
            if(channel==null||!channel.isOpen()) {
                if(factory.getPassword()==null||factory.getPassword().isBlank())return;
                connection=factory.newConnection("patient-notice");channel=connection.createChannel();pipeline.declare(channel);service.observation().mqConnected(true);
            }
            pipeline.publish(16);
            pipeline.consume(channel,(tenant,event)->mqClaims.addAndGet(service.wake(owner+"-mq",tenant,event)),false);
        } catch(Exception e){service.observation().mqConnected(false);closeMq();LOG.debug("Patient notice MQ deferred; PG remains available ({})",e.getClass().getSimpleName());}
    }
    public void setPgEnabled(boolean enabled){pgEnabled=enabled;}
    public void setMqEnabled(boolean enabled){mqEnabled=enabled;}
    public long mqClaims(){return mqClaims.get();} public long pgClaims(){return pgClaims.get();}
    public synchronized void disconnectMq(){closeMq();}
    private void closeMq(){if(connection!=null)service.observation().mqConnected(false);try{if(channel!=null)channel.close();}catch(Exception ignored){}try{if(connection!=null)connection.close();}catch(Exception ignored){}channel=null;connection=null;}
    @Override public synchronized void stop(){running=false;if(lanes!=null)lanes.shutdownNow();closeMq();}
    @Override public void stop(Runnable callback){stop();callback.run();}
    @Override public boolean isRunning(){return running;}
    @Override public int getPhase(){return Integer.MAX_VALUE-100;}
}
