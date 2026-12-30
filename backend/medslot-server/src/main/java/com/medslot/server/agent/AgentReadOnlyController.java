package com.medslot.server.agent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.domain.agent.AgentEventStreamModel.SafeRunSnapshot;
import com.medslot.domain.agent.AgentEventStreamModel.StreamProtocolException;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.RuntimeExceptionEx;
import com.medslot.infrastructure.agent.RecoverableAgentRuntimeService.StartHttpRunResult;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * D-M08-05 r2 §11: Formal PATIENT read-only negotiation HTTP & resumable SSE controller.
 *
 * <p>Registered ONLY when {@code medslot.agent.ro-stream.enabled=true} (default OFF).
 * Exposes strictly 6 read-only negotiation operations under {@code /api/tenants/{tenantId}/agent-runs}
 * with real OpenAPI object schemas and streaming 16 KiB+1 request body enforcement.
 */
@RestController
@Profile("identity")
@ConditionalOnProperty(name = "medslot.agent.ro-stream.enabled", havingValue = "true", matchIfMissing = false)
@RequestMapping("/api/tenants/{tenantId}/agent-runs")
@Tag(name = "智能预约只读协商", description = "仅PATIENT本人有效原登录会话可访问的只读协商与可恢复事件流；默认关闭，不产生任何正式号源占用或预约写入。")
public final class AgentReadOnlyController {

    private static final int MAX_BODY_BYTES = 16_384;

    private static final ObjectMapper STRICT_MAPPER = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Schema(name = "AgentRoStartRequest", description = "发起本人只读协商请求体")
    public record AgentRoStartRequest(
        @Schema(description = "本人待预约检查单UUID", requiredMode = Schema.RequiredMode.REQUIRED, example = "11111111-1111-1111-1111-111111111111")
        UUID orderId,
        @Schema(description = "患者自然语言只读协商需求（不落原文库）", requiredMode = Schema.RequiredMode.REQUIRED, example = "明天上午，两项同一天完成，只能用甲设备")
        String utterance
    ) {}

    @Schema(name = "AgentRoTurnRequest", description = "提交下一轮只读协商输入请求体")
    public record AgentRoTurnRequest(
        @Schema(description = "补充或澄清的中文预约偏好", requiredMode = Schema.RequiredMode.REQUIRED, example = "两项必须同一天完成，只能用甲设备，最晚10点结束")
        String utterance,
        @Schema(description = "当前Run乐观锁版本号（>=1）", requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", example = "2")
        Long expectedRunVersion
    ) {}

    @Schema(name = "AgentRoDecisionRequest", description = "确认或拒绝待定只读条件调整请求体")
    public record AgentRoDecisionRequest(
        @Schema(description = "待确认动作ID", requiredMode = Schema.RequiredMode.REQUIRED, example = "act-12345678")
        String pendingActionId,
        @Schema(description = "待确认DECIDE_V2规范摘要", requiredMode = Schema.RequiredMode.REQUIRED)
        String decisionDigest,
        @Schema(description = "是否接受该精确只读条件调整（绝不授权正式预占或预约）", requiredMode = Schema.RequiredMode.REQUIRED, example = "true")
        Boolean accept,
        @Schema(description = "当前Run乐观锁版本号（>=1）", requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", example = "3")
        Long expectedRunVersion
    ) {}

    @Schema(name = "AgentRoControlRequest", description = "暂停、恢复或取消只读协商Run请求体")
    public record AgentRoControlRequest(
        @Schema(description = "控制动作", requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"PAUSE", "RESUME", "CANCEL"}, example = "PAUSE")
        String action,
        @Schema(description = "当前Run乐观锁版本号（>=1）", requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", example = "2")
        Long expectedRunVersion
    ) {}

    @Schema(name = "AgentRoStartResponse", description = "发起只读协商响应")
    public record AgentRoStartResponse(SafeRunSnapshot run, boolean replayed) {}

    @Schema(name = "AgentRoErrorResponse", description = "脱敏错误响应")
    public record AgentRoErrorResponse(String code, String message) {}

    private final RecoverableAgentRuntimeService runtime;
    private final AgentReadOnlyWorker worker;
    private final AgentRunSseStreamer streamer;

    public AgentReadOnlyController(
        RecoverableAgentRuntimeService runtime,
        AgentReadOnlyWorker worker,
        AgentRunSseStreamer streamer
    ) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.worker = worker;
        this.streamer = Objects.requireNonNull(streamer, "streamer");
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
        summary = "发起本人只读协商会话",
        description = "仅PATIENT本人。需提供UUID格式Idempotency-Key；同键同载荷幂等重放返回200（不重调Python、不重复唤醒），新创建返回202与Location。绝不占用号源或创建正式预约。",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = AgentRoStartRequest.class))
        )
    )
    @ApiResponses({
        @ApiResponse(responseCode = "202", description = "已受理并创建只读协商Run", headers = @Header(name = "Location", description = "Run详情路径")),
        @ApiResponse(responseCode = "200", description = "幂等重放已有Run"),
        @ApiResponse(responseCode = "400", description = "参数、JSON字段或Idempotency-Key非法"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT、跨租户或原登录不匹配"),
        @ApiResponse(responseCode = "404", description = "检查单不存在或不属于本人"),
        @ApiResponse(responseCode = "409", description = "同Idempotency-Key载荷冲突"),
        @ApiResponse(responseCode = "413", description = "请求体超过16 KiB上限")
    })
    public ResponseEntity<AgentRoStartResponse> startRun(
        Authentication auth,
        @PathVariable UUID tenantId,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        HttpServletRequest request
    ) throws IOException {
        Actor actor = requireActor(auth);
        UUID idemKey = parseRequiredUuidHeader(idempotencyKeyHeader, "Idempotency-Key");
        AgentRoStartRequest req = parseStrictStreamingBody(request, AgentRoStartRequest.class);
        if (req.orderId() == null) {
            throw new RuntimeExceptionEx(400, "MISSING_ORDER_ID", "orderId is required");
        }
        StartHttpRunResult res = runtime.startRunHttp(actor, tenantId, req.orderId(), idemKey, req.utterance());
        HttpHeaders h = noStoreHeaders();
        if (res.replayed()) {
            // §9.4: Replay MUST NOT re-wake worker!
            return ResponseEntity.ok().headers(h).body(new AgentRoStartResponse(res.snapshot(), true));
        }
        if (worker != null) worker.triggerLocalScanSoon();
        h.setLocation(URI.create("/api/tenants/" + tenantId + "/agent-runs/" + res.snapshot().runId()));
        return ResponseEntity.accepted().headers(h).body(new AgentRoStartResponse(res.snapshot(), false));
    }

    @GetMapping(value = "/{runId}", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "查询本人只读协商安全快照", description = "仅创建该Run的原有效PATIENT登录会话可读；经CKPT_V2全链、VERIFIED主工具账本与实时事实复核后输出白名单逐项候选与试算提示，Cache-Control: no-store。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "当前安全快照（含validityState及逐项候选详情）"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非原登录会话或跨租户"),
        @ApiResponse(responseCode = "404", description = "Run不存在、属他人或非只读类型")
    })
    public ResponseEntity<SafeRunSnapshot> getRun(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID runId
    ) {
        Actor actor = requireActor(auth);
        SafeRunSnapshot snap = runtime.readSafeSnapshot(actor, tenantId, runId);
        return ResponseEntity.ok().headers(noStoreHeaders()).body(snap);
    }

    @PostMapping(value = "/{runId}/turns", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
        summary = "提交下一轮只读协商输入",
        description = "仅原登录PATIENT本人；需提供Idempotency-Key与expectedRunVersion；仅在无未决结构化决策且未超时的WAITING_USER阶段接受新输入。",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = AgentRoTurnRequest.class))
        )
    )
    @ApiResponses({
        @ApiResponse(responseCode = "202", description = "已受理并重新排队计算"),
        @ApiResponse(responseCode = "400", description = "参数非法"),
        @ApiResponse(responseCode = "401", description = "未登录"),
        @ApiResponse(responseCode = "403", description = "非原登录会话"),
        @ApiResponse(responseCode = "404", description = "Run不存在"),
        @ApiResponse(responseCode = "409", description = "存在未决决策、等待超时、版本冲突、阶段不符或预算耗尽")
    })
    public ResponseEntity<SafeRunSnapshot> submitTurn(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID runId,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        HttpServletRequest request
    ) throws IOException {
        Actor actor = requireActor(auth);
        UUID idemKey = parseRequiredUuidHeader(idempotencyKeyHeader, "Idempotency-Key");
        AgentRoTurnRequest req = parseStrictStreamingBody(request, AgentRoTurnRequest.class);
        if (req.expectedRunVersion() == null || req.expectedRunVersion() < 1L) {
            throw new RuntimeExceptionEx(400, "INVALID_RUN_VERSION", "expectedRunVersion >= 1 is required");
        }
        SafeRunSnapshot snap = runtime.submitTurnStrict(
            actor, tenantId, runId, "http-turn-" + idemKey, req.expectedRunVersion(), req.utterance());
        if (worker != null) {
            worker.notifyRunUpdated(runId);
            worker.triggerLocalScanSoon();
        }
        return ResponseEntity.accepted().headers(noStoreHeaders()).body(snap);
    }

    @PostMapping(value = "/{runId}/decisions", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
        summary = "确认或拒绝待定只读约束调整",
        description = "仅绑定精确pendingActionId与decisionDigest；接受仅修改只读协商条件，绝不授权任何正式预占或预约。",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = AgentRoDecisionRequest.class))
        )
    )
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "已拒绝建议，原条件保持不变"),
        @ApiResponse(responseCode = "202", description = "已接受精确条件修改并重新排队计算"),
        @ApiResponse(responseCode = "400", description = "参数非法"),
        @ApiResponse(responseCode = "401", description = "未登录"),
        @ApiResponse(responseCode = "403", description = "非原登录会话"),
        @ApiResponse(responseCode = "404", description = "Run不存在"),
        @ApiResponse(responseCode = "409", description = "摘要不匹配、已过期或版本冲突")
    })
    public ResponseEntity<SafeRunSnapshot> submitDecision(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID runId,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        HttpServletRequest request
    ) throws IOException {
        Actor actor = requireActor(auth);
        UUID idemKey = parseRequiredUuidHeader(idempotencyKeyHeader, "Idempotency-Key");
        AgentRoDecisionRequest req = parseStrictStreamingBody(request, AgentRoDecisionRequest.class);
        if (req.expectedRunVersion() == null || req.expectedRunVersion() < 1L
            || req.pendingActionId() == null || req.pendingActionId().isBlank()
            || req.decisionDigest() == null || req.decisionDigest().isBlank()
            || req.accept() == null) {
            throw new RuntimeExceptionEx(400, "INVALID_DECISION_REQUEST", "pendingActionId, decisionDigest, accept, expectedRunVersion are required");
        }
        SafeRunSnapshot snap = runtime.submitDecisionStrict(
            actor, tenantId, runId, "http-decide-" + idemKey, req.expectedRunVersion(),
            req.pendingActionId(), req.decisionDigest(), req.accept());
        if (worker != null) {
            worker.notifyRunUpdated(runId);
            if (req.accept()) worker.triggerLocalScanSoon();
        }
        return (req.accept() ? ResponseEntity.accepted() : ResponseEntity.ok())
            .headers(noStoreHeaders()).body(snap);
    }

    @PostMapping(value = "/{runId}/controls", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
        summary = "暂停、恢复或取消只读协商Run",
        description = "支持PAUSE、RESUME、CANCEL。取消Run绝不会取消任何正式预约；RESUME不复活已过期决策。",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = AgentRoControlRequest.class))
        )
    )
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "已暂停或取消"),
        @ApiResponse(responseCode = "202", description = "已恢复并重新排队"),
        @ApiResponse(responseCode = "400", description = "非法控制动作"),
        @ApiResponse(responseCode = "401", description = "未登录"),
        @ApiResponse(responseCode = "403", description = "非原登录会话"),
        @ApiResponse(responseCode = "404", description = "Run不存在"),
        @ApiResponse(responseCode = "409", description = "阶段、过期或版本冲突")
    })
    public ResponseEntity<SafeRunSnapshot> controlRun(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID runId,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        HttpServletRequest request
    ) throws IOException {
        Actor actor = requireActor(auth);
        UUID idemKey = parseRequiredUuidHeader(idempotencyKeyHeader, "Idempotency-Key");
        AgentRoControlRequest req = parseStrictStreamingBody(request, AgentRoControlRequest.class);
        if (req.expectedRunVersion() == null || req.expectedRunVersion() < 1L
            || req.action() == null || req.action().isBlank()) {
            throw new RuntimeExceptionEx(400, "INVALID_CONTROL_REQUEST", "action and expectedRunVersion >= 1 are required");
        }
        SafeRunSnapshot snap = runtime.controlRunStrict(
            actor, tenantId, runId, "http-ctrl-" + idemKey, req.expectedRunVersion(), req.action());
        if (worker != null) {
            worker.notifyRunUpdated(runId);
            if ("RESUME".equalsIgnoreCase(req.action().trim())) worker.triggerLocalScanSoon();
        }
        boolean async = "RESUME".equalsIgnoreCase(req.action().trim()) && "RUNNING".equals(snap.phase());
        return (async ? ResponseEntity.accepted() : ResponseEntity.ok())
            .headers(noStoreHeaders()).body(snap);
    }

    @GetMapping(value = "/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "订阅可恢复SSE协商事件流", description = "仅支持Authorization Bearer认证，禁止URL查询参数传令牌。支持Last-Event-ID(runId/seq)断点续传与超过512条自动快照重置；终态且已追平返回204；单连接最长120秒。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "SSE事件流", content = @Content(mediaType = "text/event-stream", schema = @Schema(type = "string"))),
        @ApiResponse(responseCode = "204", description = "Run已处于终态且客户端已接收全部事件"),
        @ApiResponse(responseCode = "400", description = "Last-Event-ID格式错误、跨Run或URL带token参数"),
        @ApiResponse(responseCode = "401", description = "未登录"),
        @ApiResponse(responseCode = "403", description = "非原登录会话"),
        @ApiResponse(responseCode = "404", description = "Run不存在"),
        @ApiResponse(responseCode = "409", description = "Last-Event-ID超出当前head_seq"),
        @ApiResponse(responseCode = "429", description = "超过单主体或单实例SSE并发连接上限")
    })
    public Object streamEvents(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID runId,
        @Parameter(description = "断点续传游标，格式为 runId/seq") @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
        HttpServletRequest request,
        HttpServletResponse response
    ) {
        if (request.getParameter("token") != null || request.getParameter("access_token") != null
            || request.getParameter("auth") != null) {
            throw new RuntimeExceptionEx(400, "QUERY_TOKEN_FORBIDDEN", "Bearer token must be sent via Authorization header only");
        }
        Actor actor = requireActor(auth);
        var opened = streamer.openStream(actor, tenantId, runId, lastEventId);
        if (opened.noContent204()) {
            return ResponseEntity.noContent().headers(noStoreHeaders()).build();
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        return opened.emitter();
    }

    @ExceptionHandler(RuntimeExceptionEx.class)
    public ResponseEntity<AgentRoErrorResponse> handleRuntimeEx(RuntimeExceptionEx ex) {
        return ResponseEntity.status(ex.status())
            .headers(noStoreHeaders())
            .contentType(MediaType.APPLICATION_JSON)
            .body(new AgentRoErrorResponse(ex.code(), ex.getMessage()));
    }

    @ExceptionHandler(StreamProtocolException.class)
    public ResponseEntity<AgentRoErrorResponse> handleStreamEx(StreamProtocolException ex) {
        return ResponseEntity.status(ex.httpStatus())
            .headers(noStoreHeaders())
            .contentType(MediaType.APPLICATION_JSON)
            .body(new AgentRoErrorResponse(ex.code(), ex.getMessage()));
    }

    private static Actor requireActor(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof Actor actor)) {
            throw new RuntimeExceptionEx(401, "UNAUTHENTICATED", "Valid Bearer session required");
        }
        return actor;
    }

    private static UUID parseRequiredUuidHeader(String raw, String headerName) {
        if (raw == null || raw.isBlank()) {
            throw new RuntimeExceptionEx(400, "MISSING_HEADER", headerName + " UUID header is required");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            throw new RuntimeExceptionEx(400, "INVALID_UUID_HEADER", headerName + " must be a valid UUID");
        }
    }

    /**
     * §11: Bounded streaming reader (16 KiB + 1 byte) — rejects oversized payloads even when
     * Content-Length is missing or chunked transfer encoding is used, without unbounded buffering.
     */
    private static <T> T parseStrictStreamingBody(HttpServletRequest request, Class<T> type) throws IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw new RuntimeExceptionEx(413, "PAYLOAD_TOO_LARGE", "Request body exceeds 16 KiB limit");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(4096, MAX_BODY_BYTES));
        byte[] buf = new byte[2048];
        int total = 0;
        try (InputStream in = request.getInputStream()) {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new RuntimeExceptionEx(413, "PAYLOAD_TOO_LARGE", "Request body exceeds 16 KiB limit");
                }
                out.write(buf, 0, n);
            }
        }
        if (total == 0) {
            throw new RuntimeExceptionEx(400, "EMPTY_BODY", "Request body is required");
        }
        try {
            return STRICT_MAPPER.readValue(out.toString(StandardCharsets.UTF_8), type);
        } catch (Exception ex) {
            throw new RuntimeExceptionEx(400, "INVALID_JSON_BODY", "Strict JSON validation failed");
        }
    }

    private static HttpHeaders noStoreHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setCacheControl("no-store");
        return h;
    }
}
