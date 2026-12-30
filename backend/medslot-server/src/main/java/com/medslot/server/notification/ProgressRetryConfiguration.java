package com.medslot.server.notification;

import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.infrastructure.notification.*;
import java.util.concurrent.*;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.*;

@Configuration @Profile("identity")
public class ProgressRetryConfiguration {
    @Bean SolveProgressService solveProgressService(IdentityService identity,RecoveryPlanService recovery){return new SolveProgressService(identity,recovery);}
    @Bean SolveProgressSseStreamer solveProgressStreamer(SolveProgressService service){return new SolveProgressSseStreamer(service);}
    @Bean NotificationFailureService notificationFailureService(IdentityService identity,PatientNotificationService notifications){return new NotificationFailureService(identity,notifications);}
    @Bean SmartLifecycle bookingProgressMaintenance(SolveProgressService service) {
        return new SmartLifecycle(){
            private volatile boolean running;private ScheduledExecutorService timer;
            public void start(){if(running)return;running=true;timer=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"booking-progress-expiry");t.setDaemon(true);return t;});
                timer.scheduleWithFixedDelay(()->{try{service.sweepInterrupted();}catch(Exception unavailable){org.slf4j.LoggerFactory.getLogger(ProgressRetryConfiguration.class).warn("Booking progress expiry deferred: {}",unavailable.getClass().getSimpleName());}},2,2,TimeUnit.SECONDS);}
            public void stop(){running=false;if(timer!=null){timer.shutdownNow();try{timer.awaitTermination(5,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}}}public boolean isRunning(){return running;}
        };
    }
}
