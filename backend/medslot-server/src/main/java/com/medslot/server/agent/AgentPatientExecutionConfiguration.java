package com.medslot.server.agent;

import com.medslot.domain.scheduling.TieredOrderScheduler.CpSatDelegate;
import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.*;
import com.medslot.infrastructure.availability.CpSatSubprocessClient;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.identity.IdentityService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * D-M08-06 r1 §3.1: Independent feature-flagged configuration for patient self-service formal
 * booking & change execution.
 *
 * <p>DEFAULT OFF ({@code medslot.agent.patient-execution.enabled=false}) and strictly depends on
 * {@code identity} profile AND {@code medslot.agent.ro-stream.enabled=true}. When dependencies are
 * missing, ZERO write routes are registered and a sanitized configuration notice is logged.
 */
@Configuration
@Profile("identity")
public class AgentPatientExecutionConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AgentPatientExecutionConfiguration.class);

    @Configuration
    @ConditionalOnExpression("'${medslot.agent.ro-stream.enabled:false}' == 'true' && '${medslot.agent.patient-execution.enabled:false}' == 'true'")
    static class EnabledExecutionConfig {

        @Bean
        AgentBookingExecutionService agentBookingExecutionService(
            IdentityService identity,
            RecoverableAgentRuntimeService runtime,
            ReadOnlyNegotiationService negotiation
        ) {
            CpSatDelegate cpSat = resolveOptionalCpSat();
            var ds = identity.dataSource();
            var planSvc = new SchedulePlanService(ds, identity, cpSat);
            return new AgentBookingExecutionService(ds, identity, planSvc, negotiation, runtime);
        }

        @Bean
        AgentChangeExecutionService agentChangeExecutionService(
            IdentityService identity
        ) {
            CpSatDelegate cpSat = resolveOptionalCpSat();
            var ds = identity.dataSource();
            var chgSvc = new AppointmentChangeService(ds, identity, cpSat, 3000L);
            return new AgentChangeExecutionService(ds, identity, chgSvc);
        }

        @Bean
        AgentPatientExecutionService agentPatientExecutionService(
            IdentityService identity,
            RecoverableAgentRuntimeService runtime,
            AgentBookingExecutionService bookingExec,
            AgentChangeExecutionService changeExec,
            @Value("${medslot.agent.ro-stream.routing-mode:AUTO}") String routingMode
        ) {
            RoutingMode mode = RoutingMode.valueOf(routingMode.trim().toUpperCase());
            return new AgentPatientExecutionService(
                identity.dataSource(), identity, runtime, bookingExec, changeExec, mode, resolveOptionalCpSat());
        }

        private static CpSatDelegate resolveOptionalCpSat() {
            String solverCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
            if (solverCp != null && !solverCp.isBlank()) {
                String javaBin = System.getProperty("java.home") + "/bin/java";
                return new CpSatSubprocessClient(javaBin, solverCp, 2);
            }
            return null;
        }
    }

    @Configuration
    @ConditionalOnExpression("'${medslot.agent.ro-stream.enabled:false}' != 'true' && '${medslot.agent.patient-execution.enabled:false}' == 'true'")
    static class MissingDependencyGuardConfig {
        @PostConstruct
        void warnMissingDependency() {
            log.warn("medslot.agent.patient-execution.enabled=true requires medslot.agent.ro-stream.enabled=true; "
                + "all patient execution write routes remain DISABLED.");
        }
    }
}
