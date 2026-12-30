package com.medslot.server.agent;

import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.PatientTimePreferenceService;
import com.medslot.infrastructure.agent.ReadOnlyNegotiationService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * D-M08-05 r2 §11: Explicit feature-flagged configuration for patient read-only Agent HTTP,
 * resumable SSE, and bounded background worker.
 *
 * <p>DEFAULT OFF ({@code matchIfMissing = false}): when disabled, ZERO Agent routes, ZERO Agent
 * workers, and ZERO OpenAPI Agent operations are registered.
 */
@Configuration
@Profile("identity")
@ConditionalOnProperty(name = "medslot.agent.ro-stream.enabled", havingValue = "true", matchIfMissing = false)
public class AgentReadOnlyConfiguration {

    @Bean
    ReadOnlyNegotiationService readOnlyNegotiationService(IdentityService identity) {
        return new ReadOnlyNegotiationService(identity);
    }

    @Bean
    PatientTimePreferenceService patientTimePreferenceService(IdentityService identity) {
        return new PatientTimePreferenceService(identity);
    }

    @Bean
    RecoverableAgentRuntimeService recoverableAgentRuntimeService(
        IdentityService identity,
        ReadOnlyNegotiationService negotiation,
        PatientTimePreferenceService preferenceService
    ) {
        var ds = identity.dataSource();
        return new RecoverableAgentRuntimeService(ds, identity, negotiation, new TransactionalOutbox(ds),
            null, null, preferenceService);
    }

    @Bean
    AgentReadOnlyWorker agentReadOnlyWorker(
        RecoverableAgentRuntimeService runtime,
        IdentityService identity,
        @Value("${medslot.agent.ro-stream.worker-id:}") String workerId,
        @Value("${medslot.agent.ro-stream.lease-seconds:15}") long leaseSeconds,
        @Value("${medslot.agent.ro-stream.renew-ms:5000}") long renewMs,
        @Value("${medslot.agent.ro-stream.max-concurrent:2}") int maxConcurrent,
        @Value("${medslot.agent.ro-stream.pg-scan-ms:1000}") long pgScanMs,
        @Value("${medslot.agent.ro-stream.waiting-ttl-seconds:900}") long waitingTtlSeconds,
        @Value("${medslot.agent.ro-stream.horizon-days:7}") int horizonDays,
        @Value("${medslot.agent.ro-stream.routing-mode:AUTO}") String routingMode,
        @Value("${medslot.agent.ro-stream.mq-enabled:false}") boolean mqEnabled,
        @Value("${medslot.agent.ro-stream.mq-prefix:medslot.ro.default}") String mqPrefix,
        @Value("${medslot.agent.ro-stream.pg-scan-enabled:true}") boolean pgScanEnabled,
        @Value("${medslot.agent.ro-stream.local-trigger-enabled:true}") boolean localTriggerEnabled
    ) {
        RoutingMode mode = RoutingMode.valueOf(routingMode.trim().toUpperCase());
        CpSatDelegate cpSat = null;
        String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        if (solverCp != null && !solverCp.isBlank()) {
            String javaBin = System.getProperty("java.home") + "/bin/java";
            cpSat = new CpSatSubprocessClient(javaBin, solverCp, 2);
        }
        return new AgentReadOnlyWorker(
            runtime, identity.dataSource(), workerId,
            Duration.ofSeconds(Math.max(3L, leaseSeconds)), renewMs, maxConcurrent,
            pgScanMs, waitingTtlSeconds, horizonDays, mode, cpSat, mqEnabled, mqPrefix,
            pgScanEnabled, localTriggerEnabled);
    }

    @Bean
    AgentRunSseStreamer agentRunSseStreamer(
        RecoverableAgentRuntimeService runtime,
        AgentReadOnlyWorker worker,
        @Value("${medslot.agent.ro-stream.sse-max-per-principal:2}") int maxPerPrincipal,
        @Value("${medslot.agent.ro-stream.sse-max-per-instance:32}") int maxPerInstance,
        @Value("${medslot.agent.ro-stream.sse-heartbeat-ms:15000}") long heartbeatMs,
        @Value("${medslot.agent.ro-stream.sse-slow-write-ms:5000}") long slowWriteMs,
        @Value("${medslot.agent.ro-stream.sse-max-lifetime-ms:120000}") long maxLifetimeMs
    ) {
        return new AgentRunSseStreamer(runtime, worker, maxPerPrincipal, maxPerInstance,
            heartbeatMs, slowWriteMs, maxLifetimeMs);
    }
}
