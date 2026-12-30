package com.medslot.server;

import com.medslot.server.booking.BookingConfiguration.HoldExpiryMqWorker;
import com.medslot.server.booking.BookingConfiguration.HoldExpirySweeper;
import java.lang.reflect.Method;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.junit.jupiter.SpringExtension;

/**
 * Ensures HoldExpirySweeper and HoldExpiryMqWorker stop and await any in-flight DB work BEFORE any server IT's
 * @AfterAll drops its temporary PostgreSQL schema (D-M04-01B §1#3, D-M04-02 §2).
 */
public final class TestSweeperLifecycleExtension implements InvocationInterceptor {
    @Override
    public void interceptAfterAllMethod(
        Invocation<Void> invocation,
        ReflectiveInvocationContext<Method> invocationContext,
        ExtensionContext extensionContext
    ) throws Throwable {
        try {
            ApplicationContext ctx = SpringExtension.getApplicationContext(extensionContext);
            if (ctx != null) {
                if(ctx.containsBean("observation"))ctx.getBean("observation",com.medslot.infrastructure.observation.Observation.class).close();
                for(String name:java.util.List.of("patientNoticeWorker","agentReadOnlyWorker"))if(ctx.containsBean(name))ctx.getBean(name,org.springframework.context.SmartLifecycle.class).stop();
                if(ctx.containsBean("bookingProgressMaintenance")) {
                    ctx.getBean("bookingProgressMaintenance",org.springframework.context.SmartLifecycle.class).stop();
                }
                if (ctx.containsBean("holdExpirySweeper")) {
                    ctx.getBean(HoldExpirySweeper.class).stopAndAwait();
                }
                if (ctx.containsBean("holdExpiryMqWorker")) {
                    ctx.getBean(HoldExpiryMqWorker.class).stopAndAwait();
                }
                if (ctx.containsBean("delayImpactBackgroundScanner")) {
                    ctx.getBean(com.medslot.server.fulfillment.FulfillmentConfiguration.DelayImpactBackgroundScanner.class).stopAndAwait();
                }
                if (ctx.containsBean("incidentBackgroundWorker")) {
                    ctx.getBean(com.medslot.server.incident.IncidentConfiguration.IncidentBackgroundWorker.class).stopAndAwait();
                }
            }
        } catch (Throwable ignored) {
            // Non-Spring tests or failed context startups simply proceed to @AfterAll.
        }
        invocation.proceed();
    }
}
