package com.medslot.infrastructure.incident;

import com.medslot.domain.incident.RecoveryModel;
import com.medslot.domain.incident.RecoveryModel.*;
import com.medslot.domain.incident.RecoveryWireProtocol;
import com.medslot.domain.incident.RecoveryWireProtocol.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Isolated child-JVM client for D-M07-02 multi-appointment CP-SAT recovery (§8.2):
 * - Enforces max 2 in-flight solver processes (Semaphore), 8 MiB frame limit, and strict wall-clock kill.
 * - On Linux Docker: launches real {@code com.medslot.solver.CpSatRecoveryWorker} child JVM with OR-Tools CP-SAT.
 * - On Windows (per ADR-004 no Windows native OR-Tools JNI): runs verified Java exact brute-force oracle for small
 *   domains or bounded Java multi-appointment search, explicitly tagging proof level (never masquerades as Linux CP-SAT).
 */
public final class RecoverySubprocessClient {
    private static final Semaphore IN_FLIGHT = new Semaphore(2, true);
    private final String solverClasspath;
    private final boolean linuxEnv;

    public RecoverySubprocessClient() {
        this(discoverSolverClasspath());
    }

    public RecoverySubprocessClient(String solverClasspath) {
        this.solverClasspath = solverClasspath;
        this.linuxEnv = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    }

    public boolean isLinuxCpSatAvailable() {
        return linuxEnv && solverClasspath != null && !solverClasspath.isBlank();
    }

    public record ClientSolveOutput(RecoverySolveResult result, String engineTag, long workerPid) {}

    public ClientSolveOutput solve(RecoveryProblem problem, int topK, long timeoutMillis) {
        return solve(problem, topK, timeoutMillis, null);
    }

    public ClientSolveOutput solve(RecoveryProblem problem, int topK, long timeoutMillis, String testFaultEnv) {
        if (isLinuxCpSatAvailable() || testFaultEnv != null) {
            return solveViaSubprocess(problem, topK, timeoutMillis, testFaultEnv);
        }
        // Windows fallback (ADR-004): exact brute-force oracle on small domains, else bounded greedy-feasible baseline
        long combos = 1L;
        for (var t : problem.tasks()) {
            combos = Math.min(100_000L, combos * Math.max(1, t.options().size()));
        }
        if (combos <= 8_192L) {
            var res = RecoveryModel.solveBruteForceOracle(problem, topK);
            return new ClientSolveOutput(res, "JAVA_EXACT_ORACLE", ProcessHandle.current().pid());
        }
        return new ClientSolveOutput(solveBoundedJavaGreedy(problem, topK), "JAVA_BOUNDED_FALLBACK", ProcessHandle.current().pid());
    }

    private ClientSolveOutput solveViaSubprocess(RecoveryProblem problem, int topK, long timeoutMillis, String testFaultEnv) {
        long t0 = System.nanoTime();
        boolean acquired = false;
        try {
            acquired = IN_FLIGHT.tryAcquire(Math.min(2000L, timeoutMillis), TimeUnit.MILLISECONDS);
            if (!acquired) {
                return new ClientSolveOutput(new RecoverySolveResult(problem.domainId(), RecoveryStatus.UNKNOWN,
                    false, 0, System.nanoTime() - t0, "SOLVER_QUEUE_SATURATED", List.of(), 0, 0), "LINUX_CPSAT_SUBPROCESS", -1L);
            }
            String javaBin = Path.of(System.getProperty("java.home"), "bin", linuxEnv ? "java" : "java.exe").toString();
            var pb = new ProcessBuilder(javaBin, "-Xmx512m", "-cp", solverClasspath, "com.medslot.solver.CpSatRecoveryWorker");
            if (testFaultEnv != null && !testFaultEnv.isBlank()) {
                pb.environment().put("MEDSLOT_RECOVERY_SOLVER_FAULT", testFaultEnv);
            }
            Process proc = pb.start();
            try {
                String reqId = UUID.randomUUID().toString();
                byte[] reqBytes = RecoveryWireProtocol.encodeRequest(new RecoveryWireRequest(reqId, problem, topK, timeoutMillis));
                try (OutputStream os = proc.getOutputStream()) {
                    RecoveryWireProtocol.writeFrame(os, reqBytes);
                }
                var exec = Executors.newSingleThreadExecutor();
                Future<byte[]> fut = exec.submit(() -> RecoveryWireProtocol.readFrame(proc.getInputStream()));
                byte[] respBytes;
                try {
                    respBytes = fut.get(timeoutMillis + 1500L, TimeUnit.MILLISECONDS);
                } catch (TimeoutException te) {
                    proc.destroyForcibly();
                    return new ClientSolveOutput(new RecoverySolveResult(problem.domainId(), RecoveryStatus.UNKNOWN,
                        false, 0, System.nanoTime() - t0, "SUBPROCESS_TIMEOUT", List.of(), 0, 0), "LINUX_CPSAT_SUBPROCESS", proc.pid());
                } finally {
                    exec.shutdownNow();
                }
                proc.waitFor(2, TimeUnit.SECONDS);
                RecoveryWireResponse wr = RecoveryWireProtocol.decodeResponse(respBytes);
                if (!reqId.equals(wr.requestId()) || !problem.domainId().equals(wr.result().domainId())) {
                    return new ClientSolveOutput(new RecoverySolveResult(problem.domainId(), RecoveryStatus.SOLVER_FAULT,
                        false, 0, System.nanoTime() - t0, "DOMAIN_OR_REQUEST_ID_MISMATCH", List.of(), 0, 0),
                        "LINUX_CPSAT_SUBPROCESS", wr.workerPid());
                }
                // Independent parent-side verification on every returned solution!
                for (var sol : wr.result().solutions()) {
                    var vr = RecoveryModel.verify(problem, sol);
                    if (!vr.valid()) {
                        return new ClientSolveOutput(new RecoverySolveResult(problem.domainId(), RecoveryStatus.SOLVER_FAULT,
                            false, 0, System.nanoTime() - t0, "PARENT_VERIFIER_REJECTED:" + vr.reason(), List.of(), 0, 0),
                            "LINUX_CPSAT_SUBPROCESS", wr.workerPid());
                    }
                }
                return new ClientSolveOutput(wr.result(), "LINUX_CPSAT_SUBPROCESS", wr.workerPid());
            } finally {
                if (proc.isAlive()) proc.destroyForcibly();
            }
        } catch (Exception ex) {
            return new ClientSolveOutput(new RecoverySolveResult(problem.domainId(), RecoveryStatus.SOLVER_FAULT,
                false, 0, System.nanoTime() - t0, "SUBPROCESS_IO_ERROR:" + ex.getClass().getSimpleName(), List.of(), 0, 0),
                "LINUX_CPSAT_SUBPROCESS", -1L);
        } finally {
            if (acquired) IN_FLIGHT.release();
        }
    }

    /** Bounded Java greedy fallback (used ONLY on Windows when combinatorics > 8192; always verified by RecoveryModel.verify). */
    private static RecoverySolveResult solveBoundedJavaGreedy(RecoveryProblem problem, int topK) {
        long t0 = System.nanoTime();
        var chosen = new LinkedHashMap<String, String>();
        var unres = new TreeSet<String>();
        var usedBuckets = new HashMap<String, Long>();
        var usedUnitSpans = new HashMap<String, List<SpanUs>>();
        var usedPatSpans = new HashMap<String, List<SpanUs>>();

        var tasksByAppt = new LinkedHashMap<String, List<RecoveryTask>>();
        for (var t : problem.tasks()) tasksByAppt.computeIfAbsent(t.appointmentId(), k -> new ArrayList<>()).add(t);

        // Place frozen & non-damaged appointments first, then damaged appointments sorted by fewest tasks first
        var orderedAppts = new ArrayList<>(problem.appointments());
        orderedAppts.sort(Comparator.comparing(RecoveryAppointment::damaged).thenComparingInt(RecoveryAppointment::targetTaskCountInR));

        for (var a : orderedAppts) {
            var aTasks = tasksByAppt.getOrDefault(a.appointmentId(), List.of());
            if (a.forceUnresolved()) {
                unres.add(a.appointmentId());
                for (var t : aTasks) {
                    var sent = t.options().stream().filter(RecoveryOption::originalSentinel).findFirst().orElse(t.options().getFirst());
                    chosen.put(t.taskId(), sent.choiceId());
                    for (var qe : sent.quantityDemands().entrySet()) usedBuckets.merge(qe.getKey(), qe.getValue(), Long::sum);
                }
                continue;
            }
            // Try to place all tasks of appointment a greedily
            var tempChosen = new LinkedHashMap<String, RecoveryOption>();
            boolean ok = true;
            for (var t : aTasks) {
                RecoveryOption picked = null;
                var sortedOpts = new ArrayList<>(t.options());
                sortedOpts.sort(Comparator.comparing(RecoveryOption::originalSentinel)
                    .thenComparingLong(RecoveryOption::absTimeShiftUs)
                    .thenComparingInt(RecoveryOption::changedResourceSlots)
                    .thenComparingInt(RecoveryOption::softPenalty));
                for (var o : sortedOpts) {
                    if (o.originalSentinel() && !t.frozen()) continue;
                    if (fits(t, o, usedPatSpans, usedUnitSpans, usedBuckets, problem.totalBucketCapacityByKey())) {
                        picked = o;
                        break;
                    }
                }
                if (picked == null) { ok = false; break; }
                tempChosen.put(t.taskId(), picked);
            }
            if (ok) {
                for (var e : tempChosen.entrySet()) {
                    var o = e.getValue();
                    chosen.put(e.getKey(), o.choiceId());
                    String pid = problem.tasks().stream().filter(x -> x.taskId().equals(e.getKey())).findFirst().get().patientId();
                    usedPatSpans.computeIfAbsent(pid, k -> new ArrayList<>()).add(o.patientSpan());
                    o.unitSpans().forEach((u, sp) -> usedUnitSpans.computeIfAbsent(u, k -> new ArrayList<>()).add(sp));
                    o.quantityDemands().forEach((q, d) -> usedBuckets.merge(q, d, Long::sum));
                }
            } else if (a.allowUnresolved()) {
                unres.add(a.appointmentId());
                for (var t : aTasks) {
                    var sent = t.options().stream().filter(RecoveryOption::originalSentinel).findFirst().orElse(t.options().getFirst());
                    chosen.put(t.taskId(), sent.choiceId());
                    sent.quantityDemands().forEach((q, d) -> usedBuckets.merge(q, d, Long::sum));
                }
            }
        }
        var probe = new RecoverySolution(Map.copyOf(chosen), Set.copyOf(unres), null,
            RecoveryModel.computeChangeSignature(chosen, unres));
        var vr = RecoveryModel.verify(problem, probe);
        if (!vr.valid()) {
            return new RecoverySolveResult(problem.domainId(), RecoveryStatus.UNKNOWN, false, 0,
                System.nanoTime() - t0, "GREEDY_VERIFIER_FAILED:" + vr.reason(), List.of(), 0, 0);
        }
        var verified = new RecoverySolution(probe.chosenChoiceIdByTask(), probe.unresolvedAppointmentIds(),
            vr.recomputedObjective(), probe.changeSignature());
        return new RecoverySolveResult(problem.domainId(), RecoveryStatus.FEASIBLE, false, 1,
            System.nanoTime() - t0, "JAVA_BOUNDED_FALLBACK", List.of(verified), 0, 0);
    }

    private static boolean fits(RecoveryTask t, RecoveryOption o, Map<String, List<SpanUs>> patSpans,
                                Map<String, List<SpanUs>> unitSpans, Map<String, Long> usedBuckets, Map<String, Long> caps) {
        for (var ps : patSpans.getOrDefault(t.patientId(), List.of())) if (ps.overlaps(o.patientSpan())) return false;
        for (var ue : o.unitSpans().entrySet()) {
            for (var us : unitSpans.getOrDefault(ue.getKey(), List.of())) if (us.overlaps(ue.getValue())) return false;
        }
        for (var qe : o.quantityDemands().entrySet()) {
            long cur = usedBuckets.getOrDefault(qe.getKey(), 0L);
            if (cur + qe.getValue() > caps.getOrDefault(qe.getKey(), 0L)) return false;
        }
        return true;
    }

    private static String discoverSolverClasspath() {
        String envCp = System.getenv("MEDSLOT_SOLVER_CLASSPATH");
        if (envCp != null && !envCp.isBlank()) return envCp;
        String propCp = System.getProperty("medslot.solver.classpath", "");
        if (!propCp.isBlank()) return propCp;
        String sysCp = System.getProperty("java.class.path", "");
        if (sysCp.contains("medslot-solver")) return sysCp;
        return null;
    }
}
