package com.medslot.server.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.medslot.domain.agent.AgentEventStreamModel;
import com.medslot.domain.agent.AgentEventStreamModel.*;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.RuntimeExceptionEx;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.StreamPageSnapshot;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * D-M08-05 r2 §11: Bounded, resumable, DB-transaction-free SSE streamer for patient read-only runs.
 *
 * <p>Key r2 hardening:
 * <ul>
 *   <li>Bounded ThreadPoolExecutors (ZERO unbounded cached pools) with clean @PreDestroy shutdown</li>
 *   <li>Tenant-scoped atomic ConcurrentHashMap.compute for per-principal (2) & per-instance (32) limits</li>
 *   <li>120s monotonic stream lifetime, 15s comment heartbeat with origin-session re-auth</li>
 *   <li>Oversized (>64 KiB) snapshot degrades to {@code event: refresh} WITHOUT {@code id:} (never advances cursor)</li>
 *   <li>5s slow-consumer write timeout terminates underlying emitter and releases write permit only on actual exit</li>
 * </ul>
 */
public final class AgentRunSseStreamer {

    public static final int MAX_STREAMS_PER_PRINCIPAL = 2;
    public static final int MAX_STREAMS_PER_INSTANCE = 32;
    public static final long HEARTBEAT_INTERVAL_MS = 15_000L;
    public static final long POLL_INTERVAL_MS = 250L;
    public static final long SLOW_WRITE_TIMEOUT_MS = 5_000L;
    public static final long MAX_STREAM_LIFETIME_MS = 120_000L;

    private static final ObjectMapper JSON = new ObjectMapper()
        .registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final RecoverableAgentRuntimeService runtime;
    private final AgentReadOnlyWorker worker;
    private final int maxPerPrincipal;
    private final int maxPerInstance;
    private final long heartbeatIntervalMs;
    private final long slowWriteTimeoutMs;
    private final long maxLifetimeMs;

    private final Semaphore instancePermits;
    private final Semaphore writePermits;
    private final ConcurrentHashMap<String, Integer> principalActive = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor streamPool;
    private final ThreadPoolExecutor writeGuardPool;

    public AgentRunSseStreamer(
        RecoverableAgentRuntimeService runtime,
        AgentReadOnlyWorker worker
    ) {
        this(runtime, worker, MAX_STREAMS_PER_PRINCIPAL, MAX_STREAMS_PER_INSTANCE,
            HEARTBEAT_INTERVAL_MS, SLOW_WRITE_TIMEOUT_MS, MAX_STREAM_LIFETIME_MS);
    }

    public AgentRunSseStreamer(
        RecoverableAgentRuntimeService runtime,
        AgentReadOnlyWorker worker,
        int maxPerPrincipal,
        int maxPerInstance,
        long heartbeatIntervalMs,
        long slowWriteTimeoutMs,
        long maxLifetimeMs
    ) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.worker = worker;
        this.maxPerPrincipal = Math.max(1, maxPerPrincipal);
        this.maxPerInstance = Math.max(1, maxPerInstance);
        this.heartbeatIntervalMs = Math.max(500L, heartbeatIntervalMs);
        this.slowWriteTimeoutMs = Math.max(200L, slowWriteTimeoutMs);
        this.maxLifetimeMs = Math.max(1_000L, maxLifetimeMs);
        this.instancePermits = new Semaphore(this.maxPerInstance);
        this.writePermits = new Semaphore(this.maxPerInstance);

        this.streamPool = new ThreadPoolExecutor(
            Math.min(4, this.maxPerInstance), this.maxPerInstance,
            30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            r -> { Thread t = new Thread(r, "agent-ro-sse-loop"); t.setDaemon(true); return t; });
        this.streamPool.allowCoreThreadTimeOut(true);

        this.writeGuardPool = new ThreadPoolExecutor(
            Math.min(4, this.maxPerInstance), this.maxPerInstance,
            30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            r -> { Thread t = new Thread(r, "agent-ro-sse-write"); t.setDaemon(true); return t; });
        this.writeGuardPool.allowCoreThreadTimeOut(true);
    }

    @PreDestroy
    public void shutdown() {
        streamPool.shutdownNow();
        writeGuardPool.shutdownNow();
    }

    public int activeInstanceStreams() {
        return maxPerInstance - instancePermits.availablePermits();
    }

    public int activePrincipalStreams(UUID tenantId, UUID principalId) {
        return principalActive.getOrDefault(principalKey(tenantId, principalId), 0);
    }

    public int peakPoolThreads() {
        return streamPool.getLargestPoolSize() + writeGuardPool.getLargestPoolSize();
    }

    private static String principalKey(UUID tenantId, UUID principalId) {
        return tenantId + ":" + principalId;
    }

    public record OpenStreamResult(boolean noContent204, SseEmitter emitter) {}

    public OpenStreamResult openStream(
        Actor actor, UUID tenantId, UUID runId, String rawLastEventId
    ) {
        Long clientCursor = null;
        if (rawLastEventId != null && !rawLastEventId.isBlank()) {
            clientCursor = Cursor.parse(rawLastEventId.trim(), runId).seq();
        }

        runtime.admitStream(actor,tenantId,runId);

        if (!instancePermits.tryAcquire()) {
            throw new RuntimeExceptionEx(429, "TOO_MANY_STREAMS", "Instance SSE stream limit reached");
        }
        String pKey = principalKey(tenantId, actor.id());
        AtomicBoolean acquiredPrincipal = new AtomicBoolean(false);
        principalActive.compute(pKey, (k, cur) -> {
            int c = cur == null ? 0 : cur;
            if (c >= maxPerPrincipal) return cur;
            acquiredPrincipal.set(true);
            return c + 1;
        });
        if (!acquiredPrincipal.get()) {
            instancePermits.release();
            throw new RuntimeExceptionEx(429, "TOO_MANY_PRINCIPAL_STREAMS", "Per-principal SSE stream limit reached");
        }

        SseEmitter emitter = new SseEmitter(maxLifetimeMs + 2_000L);
        AtomicBoolean closed = new AtomicBoolean(false);
        Runnable releaseOnce = () -> {
            if (closed.compareAndSet(false, true)) {
                principalActive.compute(pKey, (k, cur) -> (cur == null || cur <= 1) ? null : cur - 1);
                instancePermits.release();
            }
        };
        try {
        // Initial short-tx auth + head_seq check BEFORE acquiring SSE permits
        SafeRunSnapshot initSnap = runtime.readSafeSnapshot(actor, tenantId, runId);
        long initHead = Long.parseLong(initSnap.headSeq());
        if (clientCursor != null) {
            if (clientCursor > initHead) {
                throw new StreamProtocolException(409, "CURSOR_AHEAD_OF_HEAD",
                    "Last-Event-ID seq " + clientCursor + " exceeds head_seq " + initHead);
            }
            if (clientCursor == initHead && initSnap.terminal()) {
                releaseOnce.run();return new OpenStreamResult(true, null);
            }
        }

        } catch(RuntimeException failure){releaseOnce.run();throw failure;}
        emitter.onCompletion(releaseOnce);
        emitter.onTimeout(() -> {
            releaseOnce.run();
            emitter.complete();
        });
        emitter.onError(ex -> releaseOnce.run());

        final Long startCursor = clientCursor;
        try {
            streamPool.execute(() -> streamLoop(actor, tenantId, runId, startCursor, emitter, closed, releaseOnce));
        } catch (RejectedExecutionException rex) {
            releaseOnce.run();
            throw new RuntimeExceptionEx(429, "SSE_POOL_EXHAUSTED", "SSE stream pool exhausted");
        }
        return new OpenStreamResult(false, emitter);
    }

    private void streamLoop(
        Actor actor, UUID tenantId, UUID runId, Long initialCursor,
        SseEmitter emitter, AtomicBoolean closed, Runnable releaseOnce
    ) {
        BlockingQueue<Boolean> wakeups = new ArrayBlockingQueue<>(4);
        AutoCloseable sub = worker != null
            ? worker.subscribeLocalRunUpdate(runId, () -> wakeups.offer(Boolean.TRUE))
            : () -> {};
        Long cursor = initialCursor;
        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(maxLifetimeMs);
        long lastHeartbeatNanos = startNanos;

        try {
            while (!closed.get() && System.nanoTime() < deadlineNanos) {
                StreamPageSnapshot pageSnap;
                try {
                    long fetchAfter = cursor == null ? -1L : cursor;
                    int fetchLimit = cursor == null ? 0 : AgentEventStreamModel.PAGE_LIMIT;
                    pageSnap = runtime.readSafeEventsPage(actor, tenantId, runId, fetchAfter, fetchLimit);
                } catch (RuntimeExceptionEx authOrGone) {
                    // §11: After authority revocation, do NOT emit business frames; close cleanly!
                    emitter.complete();
                    return;
                }

                SafeRunSnapshot snap = pageSnap.snapshot();
                long headSeq = Long.parseLong(snap.headSeq());
                ReplayDecision dec = AgentEventStreamModel.planStep(
                    runId, headSeq, snap.terminal(), cursor, pageSnap.events());

                switch (dec.action()) {
                    case EMIT_SNAPSHOT, EMIT_RESET -> {
                        // Fetch full verified snapshot (with live FACTS_V3 check in ONE RR READ ONLY tx)
                        // and emit id:/terminal from THAT EXACT SAME headSeq (zero stale cursor mismatch!).
                        SafeRunSnapshot fullSnap = runtime.readSafeSnapshot(actor, tenantId, runId);
                        long fullHeadSeq = Long.parseLong(fullSnap.headSeq());
                        String evName = dec.action() == ReplayAction.EMIT_RESET ? "reset" : "snapshot";
                        String payload = JSON.writeValueAsString(fullSnap);
                        if (payload.getBytes(StandardCharsets.UTF_8).length > AgentEventStreamModel.MAX_FRAME_BYTES) {
                            // §11: Oversized (>64 KiB) degrades to refresh WITHOUT id: (does NOT advance cursor!)
                            String refreshBody = JSON.writeValueAsString(Map.of(
                                "runId", runId.toString(),
                                "action", "REFRESH_VIA_GET",
                                "trialOnlyNotice", AgentEventStreamModel.TRIAL_ONLY_NOTICE));
                            sendGuarded(emitter, SseEmitter.event().name("refresh").data(refreshBody));
                            emitter.complete();
                            return;
                        }
                        sendGuarded(emitter, SseEmitter.event()
                            .id(runId + "/" + fullHeadSeq)
                            .name(evName)
                            .data(payload));
                        cursor = fullHeadSeq;
                        lastHeartbeatNanos = System.nanoTime();
                        if (fullSnap.terminal()) {
                            emitter.complete();
                            return;
                        }
                    }
                    case EMIT_EVENTS -> {
                        for (SafeEvent ev : dec.eventsToEmit()) {
                            Map<String, Object> body = new LinkedHashMap<>();
                            body.put("runId", ev.runId().toString());
                            body.put("seq", ev.seqString());
                            body.put("kind", ev.kind().name());
                            body.put("phase", ev.phase());
                            body.put("outcomeCode", ev.outcomeCode());
                            body.put("summary", ev.summary());
                            body.put("createdAt", ev.createdAt() == null ? null : ev.createdAt().toString());
                            body.put("trialOnlyNotice", AgentEventStreamModel.TRIAL_ONLY_NOTICE);
                            if (snap.terminal() && ev.seq() == headSeq) {
                                body.put("terminal", true);
                            }
                            String payload = JSON.writeValueAsString(body);
                            if (payload.getBytes(StandardCharsets.UTF_8).length > AgentEventStreamModel.MAX_FRAME_BYTES) {
                                String refreshBody = JSON.writeValueAsString(Map.of(
                                    "runId", runId.toString(), "action", "REFRESH_VIA_GET"));
                                sendGuarded(emitter, SseEmitter.event().name("refresh").data(refreshBody));
                                emitter.complete();
                                return;
                            }
                            sendGuarded(emitter, SseEmitter.event()
                                .id(ev.eventId())
                                .name(ev.kind().name().toLowerCase(Locale.ROOT))
                                .data(payload));
                        }
                        cursor = dec.nextCursorSeq();
                        lastHeartbeatNanos = System.nanoTime();
                        if (dec.closeAfter()) {
                            emitter.complete();
                            return;
                        }
                        if (cursor < headSeq) {
                            continue;
                        }
                    }
                    case TERMINAL_NO_CONTENT -> {
                        emitter.complete();
                        return;
                    }
                    case WAIT_LIVE -> {
                        long nowNanos = System.nanoTime();
                        if (nowNanos - lastHeartbeatNanos >= TimeUnit.MILLISECONDS.toNanos(heartbeatIntervalMs)) {
                            sendGuarded(emitter, SseEmitter.event().comment("keep-alive"));
                            lastHeartbeatNanos = nowNanos;
                        }
                        wakeups.poll(POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
                    }
                }
            }
            if (!closed.get()) {
                emitter.complete();
            }
        } catch (TimeoutException slowConsumer) {
            emitter.completeWithError(slowConsumer);
        } catch (Exception ex) {
            if (!closed.get()) {
                try { emitter.completeWithError(ex); } catch (Exception ignored) {}
            }
        } finally {
            try { sub.close(); } catch (Exception ignored) {}
            releaseOnce.run();
        }
    }

    private void sendGuarded(SseEmitter emitter, SseEmitter.SseEventBuilder event) throws Exception {
        if (!writePermits.tryAcquire(slowWriteTimeoutMs, TimeUnit.MILLISECONDS)) {
            throw new TimeoutException("Write permit exhausted");
        }
        Future<?> f;
        try {
            f = writeGuardPool.submit(() -> {
                try {
                    emitter.send(event);
                } catch (IOException io) {
                    throw new CompletionException(io);
                } finally {
                    // Permit released ONLY when actual network write thread exits!
                    writePermits.release();
                }
            });
        } catch (RejectedExecutionException rex) {
            writePermits.release();
            throw rex;
        }
        try {
            f.get(slowWriteTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            emitter.completeWithError(te);
            f.cancel(true);
            throw te;
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof CompletionException ce && ce.getCause() != null) cause = ce.getCause();
            if (cause instanceof Exception e) throw e;
            throw new RuntimeException(cause);
        }
    }
}
