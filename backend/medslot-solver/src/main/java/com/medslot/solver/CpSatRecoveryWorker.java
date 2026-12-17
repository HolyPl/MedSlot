package com.medslot.solver;

import com.medslot.domain.incident.RecoveryModel.*;
import com.medslot.domain.incident.RecoveryWireProtocol;
import com.medslot.domain.incident.RecoveryWireProtocol.*;
import java.io.OutputStream;
import java.util.List;
import java.util.UUID;

/**
 * Isolated Linux Docker child JVM worker for D-M07-02 multi-appointment CP-SAT recovery.
 * Reads one length-prefixed {@link RecoveryWireRequest} from stdin, solves via {@link CpSatRecoverySolver},
 * and writes one length-prefixed {@link RecoveryWireResponse} to stdout.
 */
public final class CpSatRecoveryWorker {
    private CpSatRecoveryWorker() {}

    public static void main(String[] args) throws Exception {
        OutputStream protocolOut = System.out;
        System.setOut(System.err);

        long myPid = ProcessHandle.current().pid();
        byte[] reqBytes = RecoveryWireProtocol.readFrame(System.in);
        RecoveryWireRequest req = RecoveryWireProtocol.decodeRequest(reqBytes);

        String testFault = System.getenv("MEDSLOT_RECOVERY_SOLVER_FAULT");
        if (testFault != null && !testFault.isBlank()) {
            if ("KILL_SELF".equals(testFault)) {
                Runtime.getRuntime().halt(137);
            } else if (testFault.startsWith("HANG_MS:")) {
                Thread.sleep(Long.parseLong(testFault.substring("HANG_MS:".length())));
            } else if ("TRUNCATE_FRAME".equals(testFault)) {
                protocolOut.write(new byte[]{0x4D, 0x53, 0x52, 0x32, 0x00, 0x00, 0x01, 0x00, 0x01});
                protocolOut.flush();
                System.exit(0);
            } else if ("WRONG_DOMAIN".equals(testFault)) {
                var bad = new RecoverySolveResult("wrong-" + UUID.randomUUID(), RecoveryStatus.UNKNOWN, false, 0, 0,
                    "INJECTED_WRONG_DOMAIN", List.of(), 0, 0);
                RecoveryWireProtocol.writeFrame(protocolOut, RecoveryWireProtocol.encodeResponse(
                    new RecoveryWireResponse(req.requestId(), myPid, bad)));
                System.exit(0);
            }
        }

        RecoverySolveResult result = CpSatRecoverySolver.solve(req.problem(), req.topK(), req.timeoutMillis());
        RecoveryWireProtocol.writeFrame(protocolOut, RecoveryWireProtocol.encodeResponse(
            new RecoveryWireResponse(req.requestId(), myPid, result)));
    }
}
