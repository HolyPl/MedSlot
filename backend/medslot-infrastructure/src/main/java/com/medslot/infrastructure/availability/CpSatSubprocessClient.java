package com.medslot.infrastructure.availability;

import com.medslot.domain.scheduling.CpSatWireProtocol;
import com.medslot.domain.scheduling.CpSatWireProtocol.*;
import com.medslot.domain.scheduling.FiniteOrderModel.*;
import com.medslot.domain.scheduling.TieredOrderScheduler.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Parent-JVM isolated subprocess client for Linux Docker OR-Tools CP-SAT (D-M03-05 §5, D-M03-06 §4).
 *
 * <p>Zero OR-Tools JNI dependency in parent JVM. Enforces concurrency semaphore (QUEUE_FULL),
 * strict remaining wall-clock timeout with forcible child destruction & reaping, frame/protocol
 * integrity checks, requestId/domainId/PID validation, and zero leaked permits or orphan workers.
 */
public final class CpSatSubprocessClient implements CpSatDelegate {
    private final String javaExecutable;
    private final String solverClasspath;
    private final int maxConcurrency;
    private final Semaphore permits;
    private final Map<String, String> extraEnv;
    private final AtomicInteger activeWorkers = new AtomicInteger();
    private final AtomicLong lastWorkerPid = new AtomicLong(-1L);
    private final AtomicInteger totalInvocations = new AtomicInteger();

    public CpSatSubprocessClient(String javaExecutable, String solverClasspath, int maxConcurrency) {
        this(javaExecutable, solverClasspath, maxConcurrency, Map.of());
    }

    public CpSatSubprocessClient(String javaExecutable, String solverClasspath, int maxConcurrency,
                                 Map<String, String> extraEnv) {
        if (maxConcurrency < 1) throw new IllegalArgumentException("maxConcurrency must be >= 1");
        this.javaExecutable = Objects.requireNonNull(javaExecutable);
        this.solverClasspath = Objects.requireNonNull(solverClasspath);
        this.maxConcurrency = maxConcurrency;
        this.permits = new Semaphore(maxConcurrency);
        this.extraEnv = Map.copyOf(extraEnv);
    }

    public int availablePermits() { return permits.availablePermits(); }
    public int activeWorkers() { return activeWorkers.get(); }
    public long lastWorkerPid() { return lastWorkerPid.get(); }
    public int totalInvocations() { return totalInvocations.get(); }

    @Override
    public SolveReport solve(OrderProblem problem, int topK, long remainingMillis) {
        if (remainingMillis <= 0) {
            throw new CpSatFaultException(CpSatFaultKind.TIMEOUT, "no remaining budget before spawning worker");
        }
        if (!permits.tryAcquire()) {
            throw new CpSatFaultException(CpSatFaultKind.QUEUE_FULL,
                "CP-SAT subprocess concurrency limit reached (" + maxConcurrency + ")");
        }
        totalInvocations.incrementAndGet();
        activeWorkers.incrementAndGet();
        Process proc = null;
        ExecutorService readerExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "cpsat-frame-reader");
            t.setDaemon(true);
            return t;
        });
        try {
            String requestId = UUID.randomUUID().toString();
            long parentPid = ProcessHandle.current().pid();
            var pb = new ProcessBuilder(
                javaExecutable, "-Xmx256m", "-cp", solverClasspath, "com.medslot.solver.CpSatSubprocessWorker");
            pb.environment().putAll(extraEnv);
            proc = pb.start();
            final Process startedProc = proc;
            long childOsPid = startedProc.pid();
            lastWorkerPid.set(childOsPid);

            // Drain stderr asynchronously so child never blocks on stderr pipe buffer
            var stderrBuf = new StringBuilder();
            Thread stderrDrainer = new Thread(() -> {
                try (var br = new BufferedReader(new InputStreamReader(startedProc.getErrorStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (stderrBuf.length() < 4096) stderrBuf.append(line).append('\n');
                    }
                } catch (IOException ignored) {}
            }, "cpsat-stderr-drainer");
            stderrDrainer.setDaemon(true);
            stderrDrainer.start();

            // Send length-prefixed binary request frame
            byte[] reqPayload = CpSatWireProtocol.encodeRequest(new WireRequest(requestId, problem, topK, remainingMillis));
            try (OutputStream os = startedProc.getOutputStream()) {
                CpSatWireProtocol.writeFrame(os, reqPayload);
            }

            // Read length-prefixed binary response frame with strict wall-clock timeout
            Future<byte[]> frameFuture = readerExec.submit(() -> CpSatWireProtocol.readFrame(startedProc.getInputStream()));
            byte[] respPayload;
            try {
                respPayload = frameFuture.get(remainingMillis, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                destroyAndReap(startedProc);
                throw new CpSatFaultException(CpSatFaultKind.TIMEOUT,
                    "CP-SAT worker pid=" + childOsPid + " timed out after " + remainingMillis + "ms", te);
            } catch (ExecutionException ee) {
                destroyAndReap(startedProc);
                int code = safeExitCode(startedProc);
                if (code != 0) {
                    throw new CpSatFaultException(CpSatFaultKind.UNAVAILABLE,
                        "CP-SAT worker pid=" + childOsPid + " crashed exitCode=" + code + " stderr=" + stderrBuf, ee.getCause());
                }
                throw new CpSatFaultException(CpSatFaultKind.PROTOCOL_CORRUPT,
                    "CP-SAT worker pid=" + childOsPid + " corrupted/truncated frame", ee.getCause());
            }

            if (!startedProc.waitFor(Math.min(1000L, remainingMillis), TimeUnit.MILLISECONDS)) {
                destroyAndReap(startedProc);
            }
            int exitCode = safeExitCode(startedProc);
            if (exitCode != 0) {
                throw new CpSatFaultException(CpSatFaultKind.UNAVAILABLE,
                    "CP-SAT worker pid=" + childOsPid + " non-zero exit=" + exitCode + " stderr=" + stderrBuf);
            }

            WireResponse resp;
            try {
                resp = CpSatWireProtocol.decodeResponse(respPayload);
            } catch (IOException | IllegalArgumentException ex) {
                throw new CpSatFaultException(CpSatFaultKind.PROTOCOL_CORRUPT,
                    "CP-SAT worker pid=" + childOsPid + " malformed response payload", ex);
            }

            if (!requestId.equals(resp.requestId())) {
                throw new CpSatFaultException(CpSatFaultKind.PROTOCOL_CORRUPT,
                    "requestId mismatch: expected=" + requestId + " actual=" + resp.requestId());
            }
            if (!problem.domainId().equals(resp.domainId())) {
                throw new CpSatFaultException(CpSatFaultKind.DOMAIN_MISMATCH,
                    "domainId mismatch: expected=" + problem.domainId() + " actual=" + resp.domainId());
            }
            if (resp.workerPid() <= 0 || resp.workerPid() == parentPid) {
                throw new CpSatFaultException(CpSatFaultKind.PROTOCOL_CORRUPT,
                    "invalid workerPid=" + resp.workerPid() + " parentPid=" + parentPid);
            }
            lastWorkerPid.set(resp.workerPid());

            // Reconstruct ScheduleWitnesses strictly from parent's original OrderProblem option table!
            var optLookup = new HashMap<String, CandidateOption>();
            for (TaskSpec t : problem.tasks()) {
                for (CandidateOption o : t.options()) {
                    optLookup.put(t.taskId() + "|" + o.choiceId(), o);
                }
            }
            var witnesses = new ArrayList<ScheduleWitness>(resp.solutions().size());
            for (WireSolution ws : resp.solutions()) {
                var chosen = new LinkedHashMap<String, CandidateOption>(ws.chosenChoiceIdByTask().size() * 2);
                for (var e : ws.chosenChoiceIdByTask().entrySet()) {
                    CandidateOption opt = optLookup.get(e.getKey() + "|" + e.getValue());
                    if (opt == null) {
                        throw new CpSatFaultException(CpSatFaultKind.ILLEGAL_RESULT,
                            "worker returned unknown choice " + e.getKey() + "=" + e.getValue());
                    }
                    chosen.put(e.getKey(), opt);
                }
                witnesses.add(new ScheduleWitness(chosen, ws.objective()));
            }
            return new SolveReport(resp.status(), witnesses, resp.domainExhausted(),
                resp.nodesExplored(), resp.elapsedNanos(),
                "CPSAT_SUBPROCESS[pid=" + resp.workerPid() + "]:" + resp.reason());
        } catch (CpSatFaultException ex) {
            throw ex;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (proc != null) destroyAndReap(proc);
            throw new CpSatFaultException(CpSatFaultKind.UNAVAILABLE, "interrupted waiting for CP-SAT worker", ie);
        } catch (IOException ioe) {
            if (proc != null) destroyAndReap(proc);
            throw new CpSatFaultException(CpSatFaultKind.UNAVAILABLE, "failed to launch/communicate with CP-SAT worker", ioe);
        } finally {
            if (proc != null && proc.isAlive()) destroyAndReap(proc);
            readerExec.shutdownNow();
            activeWorkers.decrementAndGet();
            permits.release();
        }
    }

    private static void destroyAndReap(Process proc) {
        try {
            proc.destroyForcibly();
            proc.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static int safeExitCode(Process proc) {
        try {
            return proc.exitValue();
        } catch (IllegalThreadStateException e) {
            return -1;
        }
    }
}
