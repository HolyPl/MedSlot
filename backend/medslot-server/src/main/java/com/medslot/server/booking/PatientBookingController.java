package com.medslot.server.booking;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.availability.OrderCandidateFacade.PatientConstraintInput;
import com.medslot.infrastructure.availability.ResourceSearchRequest;
import com.medslot.infrastructure.booking.AppointmentChangeService.*;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.*;
import com.medslot.infrastructure.booking.InternalAppointmentConfirmService.*;
import com.medslot.infrastructure.booking.InternalBookingHoldService.HoldDetail;
import com.medslot.infrastructure.booking.SchedulePlanService;
import com.medslot.infrastructure.booking.SchedulePlanService.AppointmentDetailWithChanges;
import com.medslot.infrastructure.booking.SchedulePlanService.BookingOperationResult;
import com.medslot.infrastructure.booking.SchedulePlanService.GeneratePlansResult;
import com.medslot.server.identity.IdentityConfiguration.DbPoolOverloadedException;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * Formal PATIENT-self booking HTTP endpoints for D-M04-01A (§5):
 * - POST /api/tenants/{tenantId}/exam-orders/{orderId}/plans
 * - POST /api/tenants/{tenantId}/holds
 * - GET  /api/tenants/{tenantId}/holds/{holdId}
 * - GET  /api/tenants/{tenantId}/booking-operations/{operationType} (CREATE_HOLD only in 01A)
 */
@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}")
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "患者本人预约与预占", description = "仅PATIENT本人可访问。服务端权威身份决定patientId，响应禁止共享缓存（Cache-Control: no-store）。")
public class PatientBookingController {
    private static final CacheControl NO_STORE = CacheControl.noStore();

    private final SchedulePlanService service;
    private final com.medslot.infrastructure.notification.SolveProgressService progress;
    @org.springframework.beans.factory.annotation.Value("${medslot.progress-retry.enabled:true}") private boolean progressEnabled;

    public PatientBookingController(SchedulePlanService service,com.medslot.infrastructure.notification.SolveProgressService progress) {
        this.service = service;this.progress=progress;
    }

    @Schema(name = "BookingWindowInterval")
    public record WindowIntervalDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "半开窗口起点UTC ISO-8601（微秒精度）") Instant start,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "半开窗口终点UTC ISO-8601（微秒精度）") Instant end
    ) {}

    @Schema(name = "BookingPlanConstraintsInput")
    public record ConstraintsDoc(
        @Schema(description = "可选：逐检查项允许窗口映射（itemId -> 窗口数组）", nullable = true) Map<UUID, List<WindowIntervalDoc>> perItemAllowedWindows,
        @Schema(description = "可选：逐检查项必选人员资源集合", nullable = true) Map<UUID, List<UUID>> requiredStaffIds,
        @Schema(description = "可选：逐检查项必选设备集合", nullable = true) Map<UUID, List<UUID>> requiredEquipmentIds,
        @Schema(description = "可选：逐检查项偏好人员资源集合", nullable = true) Map<UUID, List<UUID>> preferredStaffIds,
        @Schema(description = "可选：逐检查项偏好设备集合", nullable = true) Map<UUID, List<UUID>> preferredEquipmentIds,
        @Schema(description = "可选：逐检查项偏好窗口映射", nullable = true) Map<UUID, List<WindowIntervalDoc>> preferredWindows,
        @Schema(description = "可选：最晚服务结束时间（UTC）", nullable = true) Instant latestServiceEnd,
        @Schema(description = "是否强制同日完成，默认false") Boolean sameDayRequired,
        @Schema(description = "是否允许跨日完成，默认true") Boolean allowCrossDay
    ) {}

    @Schema(name = "BookingGeneratePlansRequest")
    public record GeneratePlansDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", description = "任务单当前修订号；陈旧返回409") long expectedRevision,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "搜索窗口起点UTC（微秒精度）") Instant windowStart,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "搜索窗口终点UTC（半开）") Instant windowEnd,
        @Schema(minimum = "1", maximum = "5", description = "返回备选数量K（1~5，默认3）") Integer topK,
        @Schema(description = "可选硬软约束；不接受客户端时区/求解模式/超时预算", nullable = true) ConstraintsDoc constraints
    ) {}

    @Schema(name = "BookingCreateHoldRequest")
    public record CreateHoldDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "服务端已登记的不可变候选Plan ID") UUID planId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "^[0-9a-f]{64}$", description = "v3规范Plan SHA-256摘要") String planDigest
    ) {}

    @Schema(name = "BookingConfirmHoldRequest")
    public record ConfirmHoldDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", description = "当前HELD预占版本号；陈旧返回409") long expectedHoldVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "^[0-9a-f]{64}$", description = "与Hold绑定的v3规范Plan SHA-256摘要") String planDigest
    ) {}

    @Schema(name = "BookingGenerateChangePlansRequest")
    public record GenerateChangePlansDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"CANCEL", "RESCHEDULE"}, description = "变更动作：CANCEL或RESCHEDULE") String action,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", description = "当前预约版本号") long expectedVersion,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, maxLength = 256, description = "变更原因（非空，最多256字符）") String reason,
        @Schema(description = "改约时必填：目标任务ID集合（取消由服务端推导全部剩余项）", nullable = true) List<UUID> taskIds,
        @Schema(description = "改约时必填：搜索窗口起点UTC", nullable = true) Instant windowStart,
        @Schema(description = "改约时必填：搜索窗口终点UTC（半开）", nullable = true) Instant windowEnd,
        @Schema(minimum = "1", maximum = "5", description = "改约返回备选数量K（1~5，默认3）", nullable = true) Integer topK,
        @Schema(description = "可选改约硬软约束", nullable = true) ConstraintsDoc constraints
    ) {}

    @Schema(name = "BookingCommitChangeRequest")
    public record CommitChangeDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "预览阶段生成的不可变变更Plan ID") UUID planId,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "^[0-9a-f]{64}$", description = "CHANGE_V1规范摘要") String planDigest,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1", description = "当前预约版本号") long expectedVersion
    ) {}

    @Schema(name = "BookingErrorResponse")
    public record BookingErrorDoc(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "稳定业务错误码") String code,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "脱敏错误原因说明") String reason,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "是否建议患者重新生成候选方案") boolean canReplan,
        @Schema(description="冷却结束UTC；届时仍须重新验证", nullable=true) Instant retryAt,
        @Schema(description="线下服务台指引标识", nullable=true) String assistance
    ) { public BookingErrorDoc(String code,String reason,boolean canReplan){this(code,reason,canReplan,null,null);} }

    private static final Set<String> PLAN_ROOT_FIELDS = Set.of(
        "expectedRevision", "windowStart", "windowEnd", "topK", "constraints", "allowedSubstitutions");
    private static final Set<String> CONSTRAINT_FIELDS = Set.of(
        "perItemAllowedWindows", "requiredStaffIds", "requiredEquipmentIds",
        "preferredStaffIds", "preferredEquipmentIds", "preferredWindows",
        "latestServiceEnd", "sameDayRequired", "allowCrossDay");
    private static final Set<String> HOLD_FIELDS = Set.of("planId", "planDigest");
    private static final Set<String> CONFIRM_FIELDS = Set.of("expectedHoldVersion", "planDigest");
    private static final Set<String> CHANGE_PLAN_FIELDS = Set.of(
        "action", "expectedVersion", "reason", "taskIds", "windowStart", "windowEnd", "topK", "constraints", "allowedSubstitutions");
    private static final Set<String> CHANGE_COMMIT_FIELDS = Set.of("planId", "planDigest", "expectedVersion");
    private static final Set<String> SUB_FIELDS = Set.of("combinationId", "resourceKind", "sourceId", "targetId");

    @PostMapping("/exam-orders/{orderId}/plans")
    @Operation(
        summary = "患者本人生成无承诺候选方案组",
        description = "仅PATIENT本人。同一连接REPEATABLE READ只读快照读取本人任务单与五源权威事实，事务外执行Java优先/Linux CP-SAT分级求解与两层独立复核，短写事务原子失效旧组并登记最多K份不可变v3 Plan（有效期300秒）。不会自动选择第一名。",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = GeneratePlansDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "候选生成完成（含FEASIBLE、INFEASIBLE_IN_CANDIDATE_DOMAIN、LIMITED或UNKNOWN）；无解时不产生新Plan且不覆盖旧组"),
        @ApiResponse(responseCode = "400", description = "非法字段、未知字段、非法UUID/时间精度或topK超出1~5"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "同租户本人任务单不存在（非本人统一404）"),
        @ApiResponse(responseCode = "409", description = "任务单修订陈旧、规则冲突或已有未释放HELD/CONFIRMED承诺",
            content = @Content(schema = @Schema(implementation = BookingErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "数据库快照不可用或规则生效时钟不可判定")
    })
    public ResponseEntity<GeneratePlansResult> generatePlans(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID orderId,
        @RequestBody JsonNode body,
        @io.swagger.v3.oas.annotations.Parameter(description="可选客户端随机UUID关联标识，仅本人进度，不改变同步协议；重复登记409",schema=@Schema(type="string",format="uuid"))
        @RequestHeader(value="X-Progress-Id",required=false) String progressId
    ) {
        var parsed = parseGeneratePlans(body);
        if(progressId!=null) {
            if(!progressEnabled)throw new IllegalArgumentException("progress is disabled");
            UUID stream=com.medslot.server.notification.ProgressRetryController.uuid(progressId);
            try {
                var result=progress.generate(actor,tenantId,orderId,stream,parsed.expectedRevision(),parsed.windowStart(),parsed.windowEnd(),parsed.constraints(),service);
                return ResponseEntity.ok().cacheControl(NO_STORE).header("X-Progress-Id",stream.toString()).body(result);
            } catch(org.springframework.dao.DataAccessException unavailable) {
                throw new com.medslot.infrastructure.notification.PatientNotificationService.NoticeException(503,"PROGRESS_UNAVAILABLE");
            }
        }
        GeneratePlansResult result = service.generatePlans(
            actor, tenantId, orderId, parsed.expectedRevision(), parsed.windowStart(), parsed.windowEnd(), parsed.constraints());
        return ResponseEntity.ok().cacheControl(NO_STORE).body(result);
    }

    @PostMapping("/holds")
    @Operation(
        summary = "患者本人提交多资源原子预占（Hold）",
        description = "仅PATIENT本人。必须携带UUID格式Idempotency-Key请求头。锁内复核本人身份、已登记v3 Plan状态与摘要、资源安全/版本及库存配额，原子写入booking_hold、hold_item、resource_allocation、回执、Outbox与持久Timer，并条件消费Plan为SELECTED。Hold有效期最长120秒且不超过Plan有效期，每人最多2个有效Hold。首次创建201，同键同载荷幂等重放200（replayed=true）。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "客户端生成的UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = CreateHoldDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "201", description = "原子预占成功创建"),
        @ApiResponse(responseCode = "200", description = "同键同载荷幂等重放返回原结果（replayed=true）"),
        @ApiResponse(responseCode = "400", description = "缺少或非法Idempotency-Key、未知字段或非法planId/planDigest"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份、跨租户或Plan不属于本人"),
        @ApiResponse(responseCode = "409", description = "Plan已过期/已选/已失效、摘要不符、版本陈旧、同键异载荷、名额超限或资源库存竞争失败",
            content = @Content(schema = @Schema(implementation = BookingErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "时钟不确定或可重试锁冲突")
    })
    public ResponseEntity<HoldResult> createHold(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        @RequestBody JsonNode body
    ) {
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        HoldCommand cmd = parseCreateHold(body, idemKey);
        HoldResult result = service.createHold(actor, tenantId, cmd);
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).cacheControl(NO_STORE).body(result);
    }

    @GetMapping("/holds/{holdId}")
    @Operation(
        summary = "查询患者本人单条预占详情",
        description = "仅PATIENT本人。严格按(tenantId, holdId, patientId)查询，非本人或不存在统一返回404。若Hold已过expiresAt但尚未被回收，明确返回confirmable=false、expiredPendingRelease=true，不虚报资源空闲。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "返回本人预占详情与当前状态"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "预占不存在或不属于当前患者")
    })
    public ResponseEntity<HoldDetail> getHold(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID holdId
    ) {
        HoldDetail detail = service.getHold(actor, tenantId, holdId)
            .orElseThrow(IdentityService.NotFound::new);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(detail);
    }

    @PostMapping("/holds/{holdId}/confirm")
    @Operation(
        summary = "患者本人确认预占并生成正式预约",
        description = "仅PATIENT本人。必须携带独立UUID格式Idempotency-Key请求头。锁内复核本人授权、v3 schedule_plan与Hold绑定、精确自身占用排除、库存配额守恒（绝不二次扣减）与锁后数据库时钟（严格<expiresAt），同事务原子写入appointment、全部SCHEDULED exam_task、幂等回执与AppointmentConfirmed Outbox事件。首次确认201，同键同载荷幂等重放200（replayed=true）。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "本次确认操作独立的UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = ConfirmHoldDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "201", description = "正式预约原子确认成功"),
        @ApiResponse(responseCode = "200", description = "同键同载荷幂等重放返回原预约结果（replayed=true）"),
        @ApiResponse(responseCode = "400", description = "缺少或非法Idempotency-Key、未知字段或非法expectedHoldVersion/planDigest"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份、跨租户或Hold不属于本人"),
        @ApiResponse(responseCode = "409", description = "Hold已过期/非HELD状态、版本陈旧、Plan摘要或绑定不符、同键异载荷或规则/资源冲突",
            content = @Content(schema = @Schema(implementation = BookingErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "时钟不确定或可重试锁冲突")
    })
    public ResponseEntity<ConfirmResult> confirmHold(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID holdId,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        @RequestBody JsonNode body
    ) {
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        ConfirmCommand cmd = parseConfirmHold(holdId, body, idemKey);
        ConfirmResult result = service.confirmHold(actor, tenantId, cmd);
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).cacheControl(NO_STORE).body(result);
    }

    @GetMapping("/appointments/{appointmentId}")
    @Operation(
        summary = "查询患者本人单条正式预约详情",
        description = "仅PATIENT本人。严格按(tenantId, appointmentId, patientId)查询，非本人或不存在统一返回404。返回预约状态、版本、completedCount/cancelledCount、全部检查任务计划窗口及已应用变更历史（最多50条）。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "返回本人预约详情、检查任务及已应用变更历史"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "预约不存在或不属于当前患者")
    })
    public ResponseEntity<AppointmentDetailWithChanges> getAppointment(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID appointmentId
    ) {
        AppointmentDetailWithChanges detail = service.getAppointment(actor, tenantId, appointmentId)
            .orElseThrow(IdentityService.NotFound::new);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(detail);
    }

    @PostMapping("/appointments/{appointmentId}/change-plans")
    @Operation(
        summary = "患者本人生成取消或原子改约预览方案",
        description = "仅PATIENT本人。预览绝不提前占用新资源，保留原合法预约。CANCEL返回1份全部剩余未开始项的释放对照；RESCHEDULE对指定SCHEDULED目标任务精确排除自身旧占用并传播固定项DAG边界，经Java/Linux CP-SAT生成最多5份净变化备选方案（有效期300秒）。",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = GenerateChangePlansDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "变更预览生成完成（含FEASIBLE、INFEASIBLE_IN_CANDIDATE_DOMAIN、LIMITED或UNKNOWN）"),
        @ApiResponse(responseCode = "400", description = "非法字段、未知字段、空reason或非法taskIds/窗口"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "同租户本人预约不存在"),
        @ApiResponse(responseCode = "409", description = "版本陈旧、政策提前量不符、任务进行中/已签到/AT_RISK或无可变更项",
            content = @Content(schema = @Schema(implementation = BookingErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "数据库快照、连接池或时钟不可用")
    })
    public ResponseEntity<GenerateChangePlansResult> generateChangePlans(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID appointmentId,
        @RequestBody JsonNode body
    ) {
        ChangePlanRequest req = parseChangePlanRequest(body);
        GenerateChangePlansResult res = service.generateChangePlans(actor, tenantId, appointmentId, req);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(res);
    }

    @PostMapping("/appointments/{appointmentId}/cancel")
    @Operation(
        summary = "患者本人确认提交取消预约",
        description = "仅PATIENT本人。必须携带UUID格式Idempotency-Key请求头。在单一根事务内释放全部剩余未开始任务的占用、库存与配额，严格保护已完成医疗事实；整单无已执行项取消后释放订单再订资格并失效旧VERIFIED方案。同键同载荷幂等重放200（replayed=true）。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "本次取消操作独立的UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = CommitChangeDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "取消提交成功或同键幂等重放成功"),
        @ApiResponse(responseCode = "400", description = "缺少或非法Idempotency-Key、未知字段或非法载荷"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份、跨租户或非本人变更方案"),
        @ApiResponse(responseCode = "404", description = "预约不存在或不属于当前患者"),
        @ApiResponse(responseCode = "409", description = "方案过期/已消费、版本陈旧、动作或摘要不符、政策不符、存在进行中任务或同键异载荷",
            content = @Content(schema = @Schema(implementation = BookingErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "连接池过载、时钟不确定或可重试锁冲突")
    })
    public ResponseEntity<ChangeCommitResult> cancelAppointment(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID appointmentId,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        @RequestBody JsonNode body
    ) {
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        ChangeCommitCommand cmd = parseChangeCommit(body, idemKey);
        ChangeCommitResult res = service.cancelAppointment(actor, tenantId, appointmentId, cmd);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(res);
    }

    @PostMapping("/appointments/{appointmentId}/reschedule")
    @Operation(
        summary = "患者本人确认提交原子改约",
        description = "仅PATIENT本人。必须携带UUID格式Idempotency-Key请求头。在单一根事务内完成自身重叠安全替换（先退出旧目标active排斥集再装入新目标）、库存/配额净差量更新、版本推进、变更历史、幂等回执与Outbox事件；任意阶段失败整体回滚并保留原合法预约。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "本次改约操作独立的UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = CommitChangeDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "原子改约成功或同键幂等重放成功"),
        @ApiResponse(responseCode = "400", description = "缺少或非法Idempotency-Key、未知字段或非法载荷"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份、跨租户或非本人变更方案"),
        @ApiResponse(responseCode = "404", description = "预约不存在或不属于当前患者"),
        @ApiResponse(responseCode = "409", description = "方案过期/已消费、版本陈旧、动作或摘要不符、资源/库存/配额竞争或同键异载荷",
            content = @Content(schema = @Schema(implementation = BookingErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "连接池过载、时钟不确定或可重试锁冲突")
    })
    public ResponseEntity<ChangeCommitResult> rescheduleAppointment(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID appointmentId,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        @RequestBody JsonNode body
    ) {
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        ChangeCommitCommand cmd = parseChangeCommit(body, idemKey);
        ChangeCommitResult res = service.rescheduleAppointment(actor, tenantId, appointmentId, cmd);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(res);
    }

    @GetMapping("/appointments")
    @Operation(
        summary = "分页查询患者本人初始预约历史",
        description = "仅PATIENT本人。按(confirmedAt DESC, appointmentId DESC)稳定键集游标分页，默认limit=20，上限50，严格限定当前患者本人记录。本接口仅提供初始预约历史，不代表已支持取消或改约。",
        parameters = {
            @Parameter(name = "limit", in = ParameterIn.QUERY, required = false,
                schema = @Schema(type = "integer", minimum = "1", maximum = "50", defaultValue = "20"),
                description = "每页条数（1~50，默认20）"),
            @Parameter(name = "cursor", in = ParameterIn.QUERY, required = false,
                schema = @Schema(type = "string"),
                description = "上一页返回的nextCursor不透明游标（格式：<confirmedAtEpochMicros>:<appointmentId>）")
        })
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "返回当前页本人预约历史、nextCursor及hasMore"),
        @ApiResponse(responseCode = "400", description = "limit超出1~50或cursor格式非法"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户")
    })
    public ResponseEntity<AppointmentPage> listAppointments(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @RequestParam(name = "limit", required = false, defaultValue = "20") int limit,
        @RequestParam(name = "cursor", required = false) String cursor
    ) {
        AppointmentPage page = service.listAppointments(actor, tenantId, limit, cursor);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(page);
    }

    @GetMapping("/booking-operations/{operationType}")
    @Operation(
        summary = "按原幂等键恢复预约写操作权威结果",
        description = "仅PATIENT本人。原Idempotency-Key通过请求头传入（绝不进入URL）。支持operationType=CREATE_HOLD、CONFIRM、CANCEL与RESCHEDULE。返回COMMITTED（含原对象结果及当前对象状态）或UNKNOWN（未观察到提交），不泄露其他主体回执。",
        parameters = {
            @Parameter(name = "operationType", in = ParameterIn.PATH, required = true,
                schema = @Schema(allowableValues = {"CREATE_HOLD", "CONFIRM", "CANCEL", "RESCHEDULE"}), description = "操作类型：CREATE_HOLD、CONFIRM、CANCEL或RESCHEDULE"),
            @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
                schema = @Schema(type = "string", format = "uuid"), description = "原写操作使用的UUID幂等键")
        })
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "返回COMMITTED或UNKNOWN操作状态"),
        @ApiResponse(responseCode = "400", description = "不支持的operationType或缺少/非法Idempotency-Key请求头"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户")
    })
    public ResponseEntity<BookingOperationResult> getOperation(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable String operationType,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader
    ) {
        if (!Set.of("CREATE_HOLD", "CONFIRM", "CANCEL", "RESCHEDULE").contains(operationType)) {
            throw new HoldException(ErrorCode.INVALID_INPUT, "unsupported operationType: " + operationType);
        }
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        BookingOperationResult res = service.getOperation(actor, tenantId, operationType, idemKey);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(res);
    }

    // --- Exception mapping ---

    @ExceptionHandler(HoldException.class)
    ResponseEntity<BookingErrorDoc> handleHoldException(HoldException ex) {
        return switch (ex.code()) {
            case HOLD_COOLDOWN -> ResponseEntity.status(429).header("Retry-After",String.valueOf(Math.max(1,(java.time.Duration.between(Instant.now(),ex.retryAt()).toMillis()+999)/1000)))
                .cacheControl(NO_STORE).body(new BookingErrorDoc(ex.code().name(),ex.getMessage(),false,ex.retryAt(),"OFFLINE_SERVICE_DESK"));
            case INVALID_INPUT -> ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .cacheControl(NO_STORE).body(new BookingErrorDoc(ex.code().name(), ex.getMessage(), false));
            case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                .cacheControl(NO_STORE).body(new BookingErrorDoc(ex.code().name(), "access denied", false));
            case CLOCK_UNCERTAIN, SOURCE_NOT_READY, RETRYABLE_LOCK_FAILURE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(NO_STORE).body(new BookingErrorDoc(ex.code().name(), ex.getMessage(), false));
            case PLAN_EXPIRED, STALE, RESOURCE_CONFLICT, INSUFFICIENT_STOCK, INSUFFICIENT_QUOTA, USAGE_BUSY ->
                ResponseEntity.status(HttpStatus.CONFLICT)
                    .cacheControl(NO_STORE).body(new BookingErrorDoc(ex.code().name(), ex.getMessage(), true));
            case CONFLICT, IDEMPOTENCY_KEY_REUSED, LIMIT_EXCEEDED, INVALID_STATE, DEPENDENCY_NOT_READY, MISSING_ACTUAL_USAGE ->
                ResponseEntity.status(HttpStatus.CONFLICT)
                    .cacheControl(NO_STORE).body(new BookingErrorDoc(ex.code().name(), ex.getMessage(), false));
        };
    }

    @ExceptionHandler(com.medslot.infrastructure.notification.PatientNotificationService.NoticeException.class)
    ResponseEntity<BookingErrorDoc> progressError(com.medslot.infrastructure.notification.PatientNotificationService.NoticeException e) {
        return ResponseEntity.status(e.status()).cacheControl(NO_STORE).body(new BookingErrorDoc(e.code(),e.code(),false));
    }
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<BookingErrorDoc> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .cacheControl(NO_STORE).body(new BookingErrorDoc("INVALID_INPUT", ex.getMessage() == null ? "invalid request" : ex.getMessage(), false));
    }

    @ExceptionHandler(IdentityService.NotFound.class)
    ResponseEntity<Void> handleNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(NO_STORE).build();
    }

    @ExceptionHandler(IdentityService.Denied.class)
    ResponseEntity<Void> handleDenied() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(NO_STORE).build();
    }

    @ExceptionHandler({IdentityService.SnapshotUnavailable.class, IdentityService.SnapshotDeadlineExceeded.class,
        IdentityService.ClockUncertain.class, DbPoolOverloadedException.class})
    ResponseEntity<BookingErrorDoc> handleUnavailable(RuntimeException ex) {
        String code = ex instanceof DbPoolOverloadedException ? "DB_POOL_EXHAUSTED" : "SERVICE_UNAVAILABLE";
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .cacheControl(NO_STORE).body(new BookingErrorDoc(code,"service unavailable",false));
    }

    // --- Strict JSON parsing (rejects unknown fields, sub-microsecond timestamps, and client-supplied policy/budget) ---

    private record ParsedGeneratePlans(long expectedRevision, Instant windowStart, Instant windowEnd, PatientConstraintInput constraints) {}

    private static ParsedGeneratePlans parseGeneratePlans(JsonNode body) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!PLAN_ROOT_FIELDS.contains(f)) throw new IllegalArgumentException("unknown field: " + f);
        });
        long expectedRev = reqPositiveLong(body, "expectedRevision");
        Instant winStart = reqInstant(body, "windowStart");
        Instant winEnd = reqInstant(body, "windowEnd");
        if (!winStart.isBefore(winEnd)) throw new IllegalArgumentException("windowStart must be before windowEnd");
        int topK = 3;
        if (body.has("topK") && !body.get("topK").isNull()) {
            JsonNode kn = body.get("topK");
            if (!kn.isIntegralNumber()) throw new IllegalArgumentException("topK must be integer");
            topK = kn.asInt();
            if (topK < 1 || topK > SchedulePlanService.MAX_TOP_K) {
                throw new IllegalArgumentException("topK must be between 1 and " + SchedulePlanService.MAX_TOP_K);
            }
        }

        var allowedSubs = new ArrayList<ResourceSearchRequest.Substitution>();
        if (body.has("allowedSubstitutions") && !body.get("allowedSubstitutions").isNull()) {
            JsonNode sn = body.get("allowedSubstitutions");
            if (!sn.isArray() || sn.size() > 100) throw new IllegalArgumentException("invalid allowedSubstitutions");
            for (JsonNode s : sn) {
                if (!s.isObject()) throw new IllegalArgumentException("invalid substitution element");
                s.fieldNames().forEachRemaining(f -> {
                    if (!SUB_FIELDS.contains(f)) throw new IllegalArgumentException("unknown substitution field: " + f);
                });
                allowedSubs.add(new ResourceSearchRequest.Substitution(
                    reqUuid(s, "combinationId"),
                    CalendarResourceKind.valueOf(reqText(s, "resourceKind")),
                    reqUuid(s, "sourceId"),
                    reqUuid(s, "targetId")));
            }
        }

        Map<UUID, List<TimeInterval>> allowedWin = Map.of();
        Map<UUID, Set<UUID>> reqStaff = Map.of();
        Map<UUID, Set<UUID>> reqEquip = Map.of();
        Map<UUID, Set<UUID>> prefStaff = Map.of();
        Map<UUID, Set<UUID>> prefEquip = Map.of();
        Map<UUID, List<TimeInterval>> prefWin = Map.of();
        Instant latestEnd = null;
        boolean sameDay = false;
        boolean allowCross = true;

        if (body.has("constraints") && !body.get("constraints").isNull()) {
            JsonNode cn = body.get("constraints");
            if (!cn.isObject()) throw new IllegalArgumentException("constraints must be object");
            cn.fieldNames().forEachRemaining(f -> {
                if (!CONSTRAINT_FIELDS.contains(f)) throw new IllegalArgumentException("unknown constraint field: " + f);
            });
            if (cn.has("perItemAllowedWindows") && !cn.get("perItemAllowedWindows").isNull()) {
                allowedWin = parseIntervalMap(cn.get("perItemAllowedWindows"));
            }
            if (cn.has("requiredStaffIds") && !cn.get("requiredStaffIds").isNull()) {
                reqStaff = parseUuidSetMap(cn.get("requiredStaffIds"));
            }
            if (cn.has("requiredEquipmentIds") && !cn.get("requiredEquipmentIds").isNull()) {
                reqEquip = parseUuidSetMap(cn.get("requiredEquipmentIds"));
            }
            if (cn.has("preferredStaffIds") && !cn.get("preferredStaffIds").isNull()) {
                prefStaff = parseUuidSetMap(cn.get("preferredStaffIds"));
            }
            if (cn.has("preferredEquipmentIds") && !cn.get("preferredEquipmentIds").isNull()) {
                prefEquip = parseUuidSetMap(cn.get("preferredEquipmentIds"));
            }
            if (cn.has("preferredWindows") && !cn.get("preferredWindows").isNull()) {
                prefWin = parseIntervalMap(cn.get("preferredWindows"));
            }
            if (cn.has("latestServiceEnd") && !cn.get("latestServiceEnd").isNull()) {
                latestEnd = parseInstantNode(cn.get("latestServiceEnd"));
            }
            if (cn.has("sameDayRequired") && !cn.get("sameDayRequired").isNull()) {
                if (!cn.get("sameDayRequired").isBoolean()) throw new IllegalArgumentException("sameDayRequired must be boolean");
                sameDay = cn.get("sameDayRequired").asBoolean();
            }
            if (cn.has("allowCrossDay") && !cn.get("allowCrossDay").isNull()) {
                if (!cn.get("allowCrossDay").isBoolean()) throw new IllegalArgumentException("allowCrossDay must be boolean");
                allowCross = cn.get("allowCrossDay").asBoolean();
            }
        }

        // institutionZone is ALWAYS null from HTTP client -> strictly derived from trusted rule policy!
        var constraints = new PatientConstraintInput(
            allowedWin, reqStaff, reqEquip, prefStaff, prefEquip, prefWin,
            latestEnd, sameDay, allowCross, null, topK, allowedSubs);
        return new ParsedGeneratePlans(expectedRev, winStart, winEnd, constraints);
    }

    private static HoldCommand parseCreateHold(JsonNode body, UUID idempotencyKey) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!HOLD_FIELDS.contains(f)) throw new IllegalArgumentException("unknown field: " + f);
        });
        UUID planId = reqUuid(body, "planId");
        String planDigest = reqText(body, "planDigest");
        return new HoldCommand(planId, planDigest, idempotencyKey);
    }

    private static ConfirmCommand parseConfirmHold(UUID holdId, JsonNode body, UUID idempotencyKey) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!CONFIRM_FIELDS.contains(f)) throw new IllegalArgumentException("unknown field: " + f);
        });
        long expectedVer = reqPositiveLong(body, "expectedHoldVersion");
        String planDigest = reqText(body, "planDigest");
        return new ConfirmCommand(holdId, expectedVer, planDigest, idempotencyKey);
    }

    private static ChangeCommitCommand parseChangeCommit(JsonNode body, UUID idempotencyKey) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!CHANGE_COMMIT_FIELDS.contains(f)) throw new IllegalArgumentException("unknown field: " + f);
        });
        UUID planId = reqUuid(body, "planId");
        String planDigest = reqText(body, "planDigest");
        long expectedVer = reqPositiveLong(body, "expectedVersion");
        return new ChangeCommitCommand(planId, planDigest, expectedVer, idempotencyKey);
    }

    private static ChangePlanRequest parseChangePlanRequest(JsonNode body) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!CHANGE_PLAN_FIELDS.contains(f)) throw new IllegalArgumentException("unknown field: " + f);
        });
        String action = reqText(body, "action");
        long expectedVer = reqPositiveLong(body, "expectedVersion");
        String reason = reqText(body, "reason");
        if (reason.length() > 256) throw new IllegalArgumentException("reason exceeds 256 chars");

        List<UUID> taskIds = null;
        if (body.has("taskIds") && !body.get("taskIds").isNull()) {
            JsonNode tn = body.get("taskIds");
            if (!tn.isArray() || tn.size() > 50) throw new IllegalArgumentException("invalid taskIds");
            taskIds = new ArrayList<>(tn.size());
            for (JsonNode n : tn) {
                if (!n.isTextual()) throw new IllegalArgumentException("taskId must be UUID string");
                taskIds.add(UUID.fromString(n.asText()));
            }
        }
        Instant winStart = (body.has("windowStart") && !body.get("windowStart").isNull())
            ? parseInstantNode(body.get("windowStart")) : null;
        Instant winEnd = (body.has("windowEnd") && !body.get("windowEnd").isNull())
            ? parseInstantNode(body.get("windowEnd")) : null;

        int topK = 3;
        if (body.has("topK") && !body.get("topK").isNull()) {
            JsonNode kn = body.get("topK");
            if (!kn.isIntegralNumber()) throw new IllegalArgumentException("topK must be integer");
            topK = kn.asInt();
        }
        var allowedSubs = new ArrayList<ResourceSearchRequest.Substitution>();
        if (body.has("allowedSubstitutions") && !body.get("allowedSubstitutions").isNull()) {
            JsonNode sn = body.get("allowedSubstitutions");
            if (!sn.isArray() || sn.size() > 100) throw new IllegalArgumentException("invalid allowedSubstitutions");
            for (JsonNode s : sn) {
                if (!s.isObject()) throw new IllegalArgumentException("invalid substitution element");
                s.fieldNames().forEachRemaining(f -> {
                    if (!SUB_FIELDS.contains(f)) throw new IllegalArgumentException("unknown substitution field: " + f);
                });
                allowedSubs.add(new ResourceSearchRequest.Substitution(
                    reqUuid(s, "combinationId"), CalendarResourceKind.valueOf(reqText(s, "resourceKind")),
                    reqUuid(s, "sourceId"), reqUuid(s, "targetId")));
            }
        }
        Map<UUID, List<TimeInterval>> allowedWin = Map.of();
        Map<UUID, Set<UUID>> reqStaff = Map.of();
        Map<UUID, Set<UUID>> reqEquip = Map.of();
        Map<UUID, Set<UUID>> prefStaff = Map.of();
        Map<UUID, Set<UUID>> prefEquip = Map.of();
        Map<UUID, List<TimeInterval>> prefWin = Map.of();
        Instant latestEnd = null;
        boolean sameDay = false;
        boolean allowCross = true;
        if (body.has("constraints") && !body.get("constraints").isNull()) {
            JsonNode cn = body.get("constraints");
            if (!cn.isObject()) throw new IllegalArgumentException("constraints must be object");
            cn.fieldNames().forEachRemaining(f -> {
                if (!CONSTRAINT_FIELDS.contains(f)) throw new IllegalArgumentException("unknown constraint field: " + f);
            });
            if (cn.has("perItemAllowedWindows") && !cn.get("perItemAllowedWindows").isNull()) allowedWin = parseIntervalMap(cn.get("perItemAllowedWindows"));
            if (cn.has("requiredStaffIds") && !cn.get("requiredStaffIds").isNull()) reqStaff = parseUuidSetMap(cn.get("requiredStaffIds"));
            if (cn.has("requiredEquipmentIds") && !cn.get("requiredEquipmentIds").isNull()) reqEquip = parseUuidSetMap(cn.get("requiredEquipmentIds"));
            if (cn.has("preferredStaffIds") && !cn.get("preferredStaffIds").isNull()) prefStaff = parseUuidSetMap(cn.get("preferredStaffIds"));
            if (cn.has("preferredEquipmentIds") && !cn.get("preferredEquipmentIds").isNull()) prefEquip = parseUuidSetMap(cn.get("preferredEquipmentIds"));
            if (cn.has("preferredWindows") && !cn.get("preferredWindows").isNull()) prefWin = parseIntervalMap(cn.get("preferredWindows"));
            if (cn.has("latestServiceEnd") && !cn.get("latestServiceEnd").isNull()) latestEnd = parseInstantNode(cn.get("latestServiceEnd"));
            if (cn.has("sameDayRequired") && !cn.get("sameDayRequired").isNull()) sameDay = cn.get("sameDayRequired").asBoolean();
            if (cn.has("allowCrossDay") && !cn.get("allowCrossDay").isNull()) allowCross = cn.get("allowCrossDay").asBoolean();
        }
        var constraints = new PatientConstraintInput(
            allowedWin, reqStaff, reqEquip, prefStaff, prefEquip, prefWin,
            latestEnd, sameDay, allowCross, null, topK, allowedSubs);
        return new ChangePlanRequest(action, expectedVer, reason, taskIds, winStart, winEnd, constraints);
    }

    private static UUID parseUuidHeader(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Idempotency-Key header is required");
        try { return UUID.fromString(raw.trim()); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("invalid Idempotency-Key UUID"); }
    }

    private static Map<UUID, List<TimeInterval>> parseIntervalMap(JsonNode node) {
        if (!node.isObject()) throw new IllegalArgumentException("expected object map");
        var out = new LinkedHashMap<UUID, List<TimeInterval>>();
        var it = node.fields();
        while (it.hasNext()) {
            var e = it.next();
            UUID k = UUID.fromString(e.getKey());
            if (!e.getValue().isArray()) throw new IllegalArgumentException("expected interval array");
            var list = new ArrayList<TimeInterval>();
            for (JsonNode iv : e.getValue()) {
                if (!iv.isObject() || !iv.has("start") || !iv.has("end")) throw new IllegalArgumentException("invalid interval");
                list.add(new TimeInterval(parseInstantNode(iv.get("start")), parseInstantNode(iv.get("end"))));
            }
            out.put(k, list);
        }
        return out;
    }

    private static Map<UUID, Set<UUID>> parseUuidSetMap(JsonNode node) {
        if (!node.isObject()) throw new IllegalArgumentException("expected object map");
        var out = new LinkedHashMap<UUID, Set<UUID>>();
        var it = node.fields();
        while (it.hasNext()) {
            var e = it.next();
            UUID k = UUID.fromString(e.getKey());
            if (!e.getValue().isArray()) throw new IllegalArgumentException("expected UUID array");
            var set = new LinkedHashSet<UUID>();
            for (JsonNode u : e.getValue()) {
                if (!u.isTextual()) throw new IllegalArgumentException("expected UUID string");
                set.add(UUID.fromString(u.asText()));
            }
            out.put(k, set);
        }
        return out;
    }

    private static UUID reqUuid(JsonNode node, String field) {
        if (!node.has(field) || !node.get(field).isTextual()) throw new IllegalArgumentException("missing/invalid UUID: " + field);
        return UUID.fromString(node.get(field).asText());
    }

    private static String reqText(JsonNode node, String field) {
        if (!node.has(field) || !node.get(field).isTextual() || node.get(field).asText().isBlank()) {
            throw new IllegalArgumentException("missing/invalid string: " + field);
        }
        return node.get(field).asText();
    }

    private static long reqPositiveLong(JsonNode node, String field) {
        if (!node.has(field) || !node.get(field).isIntegralNumber()) throw new IllegalArgumentException("missing/invalid integer: " + field);
        long v = node.get(field).asLong();
        if (v < 1) throw new IllegalArgumentException(field + " must be >= 1");
        return v;
    }

    private static Instant reqInstant(JsonNode node, String field) {
        if (!node.has(field)) throw new IllegalArgumentException("missing timestamp: " + field);
        return parseInstantNode(node.get(field));
    }

    private static Instant parseInstantNode(JsonNode node) {
        if (node == null || !node.isTextual()) throw new IllegalArgumentException("timestamp must be ISO-8601 string");
        try {
            Instant t = Instant.parse(node.asText());
            if (t.getNano() % 1000 != 0) throw new IllegalArgumentException("sub-microsecond precision rejected");
            return t;
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("invalid ISO-8601 timestamp");
        }
    }
}
