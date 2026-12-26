package com.medslot.server.agent;

import com.medslot.infrastructure.agent.AgentChangeExecutionService;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.ChangeExecFaultPoint;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.ChangeStepResult;
import com.medslot.infrastructure.agent.AgentChangeExecutionService.ClaimedChangeLease;
import com.medslot.infrastructure.booking.AppointmentChangeService;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import java.time.Duration;
import java.util.*;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * D-M08-04 r1 §6: Standalone child JVM process for real OS halt(99) after RESCHEDULE/CANCEL TB commit before T2,
 * and fresh-PID reconciliation from authoritative PG operation_receipt.
 *
 * <p>Credentials are read ONLY from isolated child process environment variables (never CLI args).
 */
public final class AgentChangeChildWorkerMain {

    public static void main(String[] args) throws Exception {
        long pid = ProcessHandle.current().pid();
        Map<String, String> cfg = parseArgs(args);

        String dbUrl = cfg.get("dbUrl");
        String dbUser = System.getenv("MEDSLOT_CHILD_DB_USER");
        String dbPass = System.getenv("MEDSLOT_CHILD_DB_PASS");
        String tenantKey = cfg.get("tenantKey");
        String username = System.getenv("MEDSLOT_CHILD_USER");
        String password = System.getenv("MEDSLOT_CHILD_PASS");
        UUID tenantId = UUID.fromString(cfg.get("tenantId"));
        UUID execRunId = UUID.fromString(cfg.get("execRunId"));
        String mode = cfg.get("mode"); // HALT_AFTER_TB or RECONCILE
        long leaseMs = Long.parseLong(cfg.getOrDefault("leaseMs", "1000"));

        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(dbUrl);
        ds.setUser(dbUser);
        ds.setPassword(dbPass);

        IdentityService identity = new IdentityService(ds);
        AppointmentChangeService changeService = new AppointmentChangeService(ds, identity, null, 30_000L);
        AgentChangeExecutionService agentChange = new AgentChangeExecutionService(ds, identity, changeService);

        String token = identity.login(tenantKey, username, password).token();
        Actor actor = identity.authenticate(token);

        if ("HALT_AFTER_TB".equals(mode)) {
            ClaimedChangeLease lease = agentChange.claimChangeJob(tenantId, execRunId, "chg-halt-" + pid, Duration.ofMillis(leaseMs))
                .orElseThrow(() -> new IllegalStateException("No READY CHANGE_EXECUTION job to claim for " + execRunId));
            agentChange.executeChangeWithLease(actor, tenantId, execRunId, lease.workerId(), lease.fence(), pt -> {
                if (pt == ChangeExecFaultPoint.AFTER_TB_BEFORE_T2) {
                    System.out.printf("CHANGE_CHILD_HALT pid=%d fence=%d stage=%s%n",
                        pid, lease.fence(), lease.stage());
                    System.out.flush();
                    Runtime.getRuntime().halt(99);
                }
            });
            System.out.printf("CHANGE_CHILD_UNEXPECTED_NO_HALT pid=%d%n", pid);
            System.exit(2);
        } else if ("RECONCILE".equals(mode)) {
            ChangeStepResult res = agentChange.reconcileChangeRun(
                actor, tenantId, execRunId, "chg-reconcile-" + pid, Duration.ofSeconds(10));
            System.out.printf("CHANGE_CHILD_RECONCILED pid=%d stage=%s phase=%s apptId=%s changeId=%s ver=%d status=%s outcome=%s recovered=%s%n",
                pid, res.stage(), res.phase(), res.appointmentId(), res.changeId(),
                res.resultVersion(), res.appointmentStatus(), res.outcomeCode(), res.recoveredFromReceipt());
            System.out.flush();
        } else {
            throw new IllegalArgumentException("Unsupported mode: " + mode);
        }
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (String a : args) {
            if (a.startsWith("--") && a.contains("=")) {
                int i = a.indexOf('=');
                m.put(a.substring(2, i), a.substring(i + 1));
            }
        }
        return m;
    }
}
