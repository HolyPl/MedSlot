package com.medslot.server.agent;

import com.medslot.domain.scheduling.TieredOrderScheduler.RoutingMode;
import com.medslot.infrastructure.agent.*;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.database.DatabaseMigrations;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.outbox.TransactionalOutbox;
import java.util.UUID;

/**
 * D-M08-06 §7B.4: Isolated child JVM that executes ONE authorized patient execution decision
 * (H / C / G_RESCHEDULE / G_CANCEL) and calls {@code Runtime.getRuntime().halt(99)} immediately
 * AFTER TB commits the authoritative operation_receipt and BEFORE T2 updates the execution ledger.
 * A completely fresh PID (parent HTTP server) then reconciles via HTTP POST /controls RECOVER.
 */
public final class AgentPatientExecChildMain {
    public static void main(String[] args) throws Exception {
        String schema = args[0];
        UUID tenantId = UUID.fromString(args[1]);
        String token = args[2];
        UUID executionId = UUID.fromString(args[3]);
        long expectedStageVersion = Long.parseLong(args[4]);
        UUID challengeId = UUID.fromString(args[5]);
        String viewDigest = args[6];
        UUID idemKey = UUID.fromString(args[7]);
        String kind = args[8]; // BOOKING | CHANGE

        long pid = ProcessHandle.current().pid();
        var ds = DatabaseMigrations.environmentDataSource();
        ds.setCurrentSchema(schema);
        var identity = new IdentityService(ds);
        Actor actor = identity.authenticate(token);
        var neg = new ReadOnlyNegotiationService(identity);
        var runtime = new RecoverableAgentRuntimeService(ds, identity, neg, new TransactionalOutbox(ds));
        var planSvc = new SchedulePlanService(ds, identity, null);
        var bookExec = new AgentBookingExecutionService(ds, identity, planSvc, neg, runtime);
        var chgSvc = new AppointmentChangeService(ds, identity, null, 3000L);
        var chgExec = new AgentChangeExecutionService(ds, identity, chgSvc);
        var execSvc = new AgentPatientExecutionService(ds, identity, runtime, bookExec, chgExec, RoutingMode.FORCE_JAVA, null);

        System.out.println("CHILD_EXEC_PID=" + pid);
        System.out.flush();

        if ("BOOKING".equals(kind)) {
            execSvc.submitDecisionWithFaultHook(actor, tenantId, idemKey, executionId, expectedStageVersion,
                challengeId, viewDigest, "ACCEPT",
                pt -> {
                    if (pt == AgentBookingExecutionService.ExecFaultPoint.AFTER_TB_BEFORE_T2) {
                        System.out.println("CHILD_HALT_AFTER_TB_BEFORE_T2_PID=" + pid);
                        System.out.flush();
                        Runtime.getRuntime().halt(99);
                    }
                }, null);
        } else {
            execSvc.submitDecisionWithFaultHook(actor, tenantId, idemKey, executionId, expectedStageVersion,
                challengeId, viewDigest, "ACCEPT",
                null,
                pt -> {
                    if (pt == AgentChangeExecutionService.ChangeExecFaultPoint.AFTER_TB_BEFORE_T2) {
                        System.out.println("CHILD_HALT_AFTER_TB_BEFORE_T2_PID=" + pid);
                        System.out.flush();
                        Runtime.getRuntime().halt(99);
                    }
                });
        }
    }
}
