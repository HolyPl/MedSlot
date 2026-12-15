package com.medslot.solver;

import com.medslot.domain.scheduling.CpSatWireProtocol;
import com.medslot.domain.scheduling.CpSatWireProtocol.*;
import com.medslot.domain.scheduling.FiniteOrderModel.*;
import java.io.OutputStream;
import java.util.*;

/**
 * Isolated child JVM worker entry point for OR-Tools CP-SAT solving (D-M03-05 §5, D-M03-06 §4).
 *
 * <p>Runs ONLY inside Linux Docker; loads native OR-Tools JNI exclusively in this child process,
 * reads one length-prefixed {@link WireRequest} from stdin, executes {@link CpSatOrderSolver},
 * and writes one length-prefixed {@link WireResponse} to stdout.
 */
public final class CpSatSubprocessWorker {
    private CpSatSubprocessWorker() {}

    public static void main(String[] args) throws Exception {
        // Capture real stdout for binary protocol; redirect System.out to stderr so any library logs never corrupt frames!
        OutputStream protocolOut = System.out;
        System.setOut(System.err);

        long myPid = ProcessHandle.current().pid();
        byte[] reqBytes = CpSatWireProtocol.readFrame(System.in);
        WireRequest req = CpSatWireProtocol.decodeRequest(reqBytes);

        // Optional isolated test-only fault injection via explicit environment variable (Group D tests)
        String testFault = System.getenv("MEDSLOT_SOLVER_TEST_FAULT");
        if (testFault != null && !testFault.isBlank()) {
            if (testFault.equals("KILL_SELF")) {
                Runtime.getRuntime().halt(137);
            } else if (testFault.startsWith("HANG_MS:")) {
                long ms = Long.parseLong(testFault.substring("HANG_MS:".length()));
                Thread.sleep(ms);
            } else if (testFault.equals("TRUNCATE_FRAME")) {
                protocolOut.write(new byte[]{0x4D, 0x53, 0x53, 0x31, 0x00, 0x00, 0x01, 0x00, 0x01, 0x02});
                protocolOut.flush();
                System.exit(0);
            } else if (testFault.equals("WRONG_DOMAIN")) {
                var bad = new WireResponse(req.requestId(), "wrong-domain-" + UUID.randomUUID(), myPid,
                    SolveStatus.UNKNOWN, false, 0, 0, "INJECTED_WRONG_DOMAIN", List.of());
                CpSatWireProtocol.writeFrame(protocolOut, CpSatWireProtocol.encodeResponse(bad));
                System.exit(0);
            } else if (testFault.equals("FAKE_INFEASIBLE")) {
                var bad = new WireResponse(req.requestId(), req.problem().domainId(), myPid,
                    SolveStatus.INFEASIBLE_IN_CANDIDATE_DOMAIN, true, 0, 0, "INJECTED_FAKE_INFEASIBLE", List.of());
                CpSatWireProtocol.writeFrame(protocolOut, CpSatWireProtocol.encodeResponse(bad));
                System.exit(0);
            }
        }

        SolveReport report = CpSatOrderSolver.solve(req.problem(), req.topK(), req.timeoutMillis());
        var wireSols = new ArrayList<WireSolution>(report.solutions().size());
        for (ScheduleWitness w : report.solutions()) {
            var chosenIds = new LinkedHashMap<String, String>(w.chosenByTask().size() * 2);
            for (var e : w.chosenByTask().entrySet()) {
                chosenIds.put(e.getKey(), e.getValue().choiceId());
            }
            wireSols.add(new WireSolution(chosenIds, w.objective()));
        }
        var resp = new WireResponse(
            req.requestId(), req.problem().domainId(), myPid,
            report.status(), report.domainExhausted(), report.nodesExplored(),
            report.elapsedNanos(), report.reason(), wireSols);
        CpSatWireProtocol.writeFrame(protocolOut, CpSatWireProtocol.encodeResponse(resp));
    }
}
