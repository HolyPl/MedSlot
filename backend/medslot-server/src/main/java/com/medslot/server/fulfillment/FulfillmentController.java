package com.medslot.server.fulfillment;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.ErrorCode;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.booking.FulfillmentReadSupport.StaffTaskPage;
import com.medslot.infrastructure.booking.InternalFulfillmentService;
import com.medslot.infrastructure.booking.InternalFulfillmentService.TaskCommand;
import com.medslot.infrastructure.booking.InternalFulfillmentService.TaskStateResult;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.server.identity.IdentityConfiguration.DbPoolOverloadedException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Official Module 6 onsite fulfillment HTTP endpoints (D-M06-01 r1 §2, ADR-005 onsite r1 ACCEPTED):
 * - POST /exam-tasks/{taskId}/check-in (PATIENT self only)
 * - POST /exam-tasks/{taskId}/start    (assigned EXAM_STAFF only)
 * - POST /exam-tasks/{taskId}/complete (assigned EXAM_STAFF only)
 * - GET  /exam-tasks                   (assigned EXAM_STAFF waiting/in-service queue)
 */
@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}")
@Tag(name = "现场检查履约与候诊", description = "D-M06-01现场检查履约。患者本人仅可签到；仅同机构科室且实际分派的EXAM_STAFF可查询候诊/在检任务及确认开始/完成。")
public final class FulfillmentController {
    private static final CacheControl NO_STORE = CacheControl.noStore();

    private final InternalFulfillmentService fulfillmentService;

    public FulfillmentController(InternalFulfillmentService fulfillmentService) {
        this.fulfillmentService = fulfillmentService;
    }

    @Schema(name = "TaskActionRequest", description = "现场任务状态变更请求体（仅允许expectedTaskVersion，严禁客户端伪造时间戳）")
    public record TaskActionDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", description = "任务当前乐观锁版本")
        long expectedTaskVersion
    ) {}

    @Schema(name = "FulfillmentError", description = "现场履约业务错误响应")
    public record FulfillmentErrorDoc(
        @Schema(description = "业务错误码") String code,
        @Schema(description = "脱敏失败原因") String reason,
        @Schema(description = "是否可重算/重试") boolean canReplan
    ) {}

    @PostMapping("/exam-tasks/{taskId}/check-in")
    @Operation(
        summary = "患者本人现场签到",
        description = "仅PATIENT本人。SCHEDULED -> WAITING，签到时刻严格由服务端数据库时钟记录，禁止客户端补写时间。支持UUID幂等键重放，异摘要拒绝。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "本次签到独立的UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = TaskActionDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "签到成功或同键幂等重放成功"),
        @ApiResponse(responseCode = "400", description = "缺少或非法Idempotency-Key、未知/伪造字段或非法版本"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT角色或跨租户"),
        @ApiResponse(responseCode = "404", description = "任务不存在或不属于当前患者"),
        @ApiResponse(responseCode = "409", description = "任务状态非法、版本陈旧、同键异载荷或已取消",
            content = @Content(schema = @Schema(implementation = FulfillmentErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "数据库连接过载或时钟不确定")
    })
    public ResponseEntity<TaskStateResult> checkIn(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID taskId,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @RequestBody JsonNode body
    ) {
        if (!actor.tenantId().equals(tenantId)) throw new IdentityService.Denied();
        TaskCommand cmd = parseTaskCommand(taskId, idempotencyKey, body);
        TaskStateResult res = fulfillmentService.checkIn(actor, tenantId, cmd);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(res);
    }

    @PostMapping("/exam-tasks/{taskId}/start")
    @Operation(
        summary = "分派检查人员确认实际开始",
        description = "仅同机构科室且实际分派的EXAM_STAFF。WAITING -> IN_SERVICE，锁内复核开始窗口、前驱完成与最小间隔、资源资质/安全/日历/维护、booking_span_guard(含第三方WAITLIST_DELTA)及actual_usage独占，并将预留库存与配额不可逆转为已消耗一次。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "本次开始操作独立的UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = TaskActionDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "实际开始确认成功或同键幂等重放成功"),
        @ApiResponse(responseCode = "400", description = "缺少或非法Idempotency-Key、未知/伪造字段或非法版本"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非EXAM_STAFF角色、跨租户或跨科室/未分派"),
        @ApiResponse(responseCode = "404", description = "任务不存在或不可见"),
        @ApiResponse(responseCode = "409", description = "未签到、版本陈旧、前驱未满足、窗口越界、资源停用/维护/冲突或同键异载荷",
            content = @Content(schema = @Schema(implementation = FulfillmentErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "数据库连接过载或时钟不确定")
    })
    public ResponseEntity<TaskStateResult> start(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID taskId,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @RequestBody JsonNode body
    ) {
        if (!actor.tenantId().equals(tenantId)) throw new IdentityService.Denied();
        TaskCommand cmd = parseTaskCommand(taskId, idempotencyKey, body);
        TaskStateResult res = fulfillmentService.start(actor, tenantId, cmd);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(res);
    }

    @PostMapping("/exam-tasks/{taskId}/complete")
    @Operation(
        summary = "分派检查人员确认实际完成",
        description = "仅同机构科室且实际分派的EXAM_STAFF。IN_SERVICE -> COMPLETED，关闭actual_usage并保留逐主体清理保护尾段max(原分配末端,t+c)，释放原计划分配、推进版本与投影；即使越过原结束或设备事后停机也允许如实记录完成事实，绝不重复扣量或退回已消耗量。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "本次完成操作独立的UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = TaskActionDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "实际完成确认成功或同键幂等重放成功"),
        @ApiResponse(responseCode = "400", description = "缺少或非法Idempotency-Key、未知/伪造字段或非法版本"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非EXAM_STAFF角色、跨租户或跨科室/未分派"),
        @ApiResponse(responseCode = "404", description = "任务不存在或不可见"),
        @ApiResponse(responseCode = "409", description = "任务不在IN_SERVICE、版本陈旧或同键异载荷",
            content = @Content(schema = @Schema(implementation = FulfillmentErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "数据库连接过载或时钟不确定")
    })
    public ResponseEntity<TaskStateResult> complete(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID taskId,
        @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
        @RequestBody JsonNode body
    ) {
        if (!actor.tenantId().equals(tenantId)) throw new IdentityService.Denied();
        TaskCommand cmd = parseTaskCommand(taskId, idempotencyKey, body);
        TaskStateResult res = fulfillmentService.complete(actor, tenantId, cmd);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(res);
    }

    @GetMapping("/exam-tasks")
    @Operation(
        summary = "查询检查人员当前分派的候诊与在检任务清单",
        description = "仅EXAM_STAFF。按机构日与状态(WAITING/IN_SERVICE/ALL_ACTIVE)筛选当前实际分派任务，严格按(currentPlannedStart, taskId)键集分页，默认20最大50。返回预计/实际/最晚允许结束、缓冲余量、迟到/未到场审核状态及风险原因。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "返回当前分派任务分页清单"),
        @ApiResponse(responseCode = "400", description = "非法日期、状态、游标或limit参数"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非EXAM_STAFF角色或跨租户"),
        @ApiResponse(responseCode = "503", description = "数据库连接过载或时钟不确定")
    })
    public ResponseEntity<StaffTaskPage> listAssignedTasks(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @RequestParam(required = false) LocalDate day,
        @RequestParam(defaultValue = "ALL_ACTIVE") String status,
        @RequestParam(required = false) Instant cursorStart,
        @RequestParam(required = false) UUID cursorTaskId,
        @RequestParam(defaultValue = "20") int limit
    ) {
        if (!actor.tenantId().equals(tenantId)) throw new IdentityService.Denied();
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("limit must be between 1 and 50");
        StaffTaskPage page = fulfillmentService.listAssignedTasks(actor, tenantId, day, status, cursorStart, cursorTaskId, limit);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(page);
    }

    private static TaskCommand parseTaskCommand(UUID taskId, String idempotencyKey, JsonNode body) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        UUID idemUuid;
        try {
            idemUuid = UUID.fromString(idempotencyKey.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Idempotency-Key must be a valid UUID");
        }
        if (body == null || !body.isObject() || body.size() != 1 || !body.hasNonNull("expectedTaskVersion")) {
            throw new IllegalArgumentException("request body must contain only expectedTaskVersion");
        }
        JsonNode verNode = body.get("expectedTaskVersion");
        if (!verNode.isIntegralNumber() || !verNode.canConvertToLong() || verNode.longValue() < 1) {
            throw new IllegalArgumentException("expectedTaskVersion must be a positive integer");
        }
        return new TaskCommand(taskId, verNode.longValue(), idemUuid);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).cacheControl(NO_STORE)
            .body(Map.of("code", "INVALID_INPUT", "reason", "invalid request parameter", "canReplan", false));
    }

    @ExceptionHandler(IdentityService.Denied.class)
    public ResponseEntity<Map<String, Object>> forbidden(IdentityService.Denied ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(NO_STORE)
            .body(Map.of("code", "FORBIDDEN", "reason", "access denied", "canReplan", false));
    }

    @ExceptionHandler(IdentityService.NotFound.class)
    public ResponseEntity<Map<String, Object>> notFound(IdentityService.NotFound ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(NO_STORE)
            .body(Map.of("code", "NOT_FOUND", "reason", "resource not found", "canReplan", false));
    }

    @ExceptionHandler(HoldException.class)
    public ResponseEntity<Map<String, Object>> holdError(HoldException ex) {
        HttpStatus status = switch (ex.code()) {
            case INVALID_INPUT -> HttpStatus.BAD_REQUEST;
            case UNAUTHORIZED -> {
                String msg = ex.getMessage() == null ? "" : ex.getMessage();
                yield msg.contains("not found") || msg.contains("does not belong")
                    ? HttpStatus.NOT_FOUND : HttpStatus.FORBIDDEN;
            }
            case CLOCK_UNCERTAIN, SOURCE_NOT_READY, RETRYABLE_LOCK_FAILURE -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.CONFLICT;
        };
        if (ex.code() == ErrorCode.CONFLICT && ex.getMessage() != null && ex.getMessage().contains("not found")) {
            status = HttpStatus.NOT_FOUND;
        }
        return ResponseEntity.status(status).cacheControl(NO_STORE)
            .body(Map.of(
                "code", ex.code().name(),
                "reason", ex.getMessage() == null ? ex.code().name() : ex.getMessage(),
                "canReplan", ex.code() == ErrorCode.RESOURCE_CONFLICT || ex.code() == ErrorCode.STALE));
    }

    @ExceptionHandler({IdentityService.ClockUncertain.class, DbPoolOverloadedException.class})
    public ResponseEntity<Map<String, Object>> unavailable(Exception ex) {
        String code = ex instanceof DbPoolOverloadedException ? "DB_POOL_EXHAUSTED" : "CLOCK_UNCERTAIN";
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(NO_STORE)
            .body(Map.of("code", code, "reason", "service temporarily unavailable; retry safely", "canReplan", false));
    }
}
