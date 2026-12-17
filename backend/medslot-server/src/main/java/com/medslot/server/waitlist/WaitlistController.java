package com.medslot.server.waitlist;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.domain.availability.TimeInterval;
import com.medslot.infrastructure.booking.CanonicalHoldPlan;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.ErrorCode;
import com.medslot.infrastructure.booking.CanonicalHoldPlan.HoldException;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.waitlist.WaitlistService;
import com.medslot.infrastructure.waitlist.WaitlistService.*;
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
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * D-M05-01 r1 Formal PATIENT-self Waitlist & Exclusive Timed Offer HTTP API (6 operations under /api/tenants/{tenantId}/waitlist).
 * Strictly enforces PATIENT ownership, UUID Idempotency-Key, strict unknown-field rejection (forbidding self-reported
 * patientId/priority/balance), and Cache-Control: no-store.
 */
@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/waitlist")
@Tag(name = "智能候补", description = "患者本人新单候补登记、查询、限时邀请接受/拒绝与主动退出接口（仅PATIENT本人）")
public class WaitlistController {
    private static final CacheControl NO_STORE = CacheControl.noStore();

    private static final Set<String> CREATE_ENTRY_FIELDS = Set.of(
        "orderId", "orderRevision", "mode", "itemConditions", "noticeSeconds", "allowSubstitution",
        "appointmentId", "expectedAppointmentVersion", "targetItemIds", "improvementMode",
        "preferredWindows", "preferredEquipmentIds", "preferredStaffIds");
    private static final Set<String> ITEM_COND_FIELDS = Set.of(
        "itemId", "earliestDate", "latestDate", "allowedWindows", "requiredEquipmentIds", "requiredStaffIds");
    private static final Set<String> WINDOW_FIELDS = Set.of("start", "end");
    private static final Set<String> ACCEPT_FIELDS = Set.of("expectedVersion", "planDigest");
    private static final Set<String> DECLINE_FIELDS = Set.of("expectedVersion");

    private final WaitlistService service;

    public WaitlistController(WaitlistService service) {
        this.service = service;
    }

    @PostMapping("/entries")
    @Operation(
        summary = "患者本人登记新单或改约候补",
        description = "仅PATIENT本人。必须携带UUID格式Idempotency-Key请求头。支持无原预约NEW模式（整单）及已有预约CHANGE模式（指定可动任务子集与EARLIER/BETTER严格改善），显式拒绝自报patientId/priority/balance字段（400）。登记仅授权系统在绑定条件内限时预占，绝不自动确认预约。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = WaitlistCreateEntryDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "201", description = "候补登记成功（WAITING）"),
        @ApiResponse(responseCode = "200", description = "同键同载荷幂等重放成功（replayed=true）"),
        @ApiResponse(responseCode = "400", description = "非法字段、未知字段、自报敏感字段或非法Idempotency-Key"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "订单不存在或不属于当前患者"),
        @ApiResponse(responseCode = "409", description = "CHANGE模式未开放、已有有效预约/预占/候补、规则不允许候补、修订不符或同键异载荷",
            content = @Content(schema = @Schema(implementation = WaitlistErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "时钟不确定或连接池过载")
    })
    public ResponseEntity<EntrySummary> createEntry(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        @RequestBody JsonNode body
    ) {
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        CreateEntryCommand cmd = parseCreateEntry(body, idemKey);
        EntrySummary res = service.createEntry(actor, tenantId, cmd);
        HttpStatus status = res.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).cacheControl(NO_STORE).body(res);
    }

    @GetMapping("/entries")
    @Operation(
        summary = "分页查询患者本人候补登记列表",
        description = "仅PATIENT本人。按(registered_at, id)降序稳定键集分页，默认20条，最大50条；禁止泄露他人队列顺序。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "返回本人候补登记分页"),
        @ApiResponse(responseCode = "400", description = "非法cursor或limit参数"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户")
    })
    public ResponseEntity<EntryPage> listEntries(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @RequestParam(name = "cursor", required = false) String cursor,
        @RequestParam(name = "limit", defaultValue = "20") int limit
    ) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("limit must be 1..50");
        Instant curAt = null;
        UUID curId = null;
        if (cursor != null && !cursor.isBlank()) {
            String[] parts = cursor.split(":", 2);
            if (parts.length != 2) throw new IllegalArgumentException("invalid cursor format");
            curAt = CanonicalHoldPlan.fromEpochMicros(Long.parseLong(parts[0]));
            curId = UUID.fromString(parts[1]);
        }
        return ResponseEntity.ok().cacheControl(NO_STORE).body(service.listEntries(actor, tenantId, curAt, curId, limit));
    }

    @GetMapping("/entries/{entryId}")
    @Operation(
        summary = "查询患者本人单条候补详情及邀请历史",
        description = "仅PATIENT本人。严格按(tenantId, entryId, patientId)查询，非本人或不存在统一返回404。以数据库当前时间计算effectiveExpired，绝不在GET中偷写状态。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "返回候补详情、有效邀请及历史邀请列表"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "候补登记不存在或不属于当前患者")
    })
    public ResponseEntity<EntryDetail> getEntry(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID entryId,
        @RequestParam(name = "offerLimit", defaultValue = "20") int offerLimit
    ) {
        if (offerLimit < 1 || offerLimit > 50) throw new IllegalArgumentException("offerLimit must be 1..50");
        EntryDetail detail = service.getEntry(actor, tenantId, entryId, offerLimit)
            .orElseThrow(IdentityService.NotFound::new);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(detail);
    }

    @PostMapping("/offers/{offerId}/accept")
    @Operation(
        summary = "患者本人明确接受限时候补邀请并确认正式预约",
        description = "仅PATIENT本人。必须携带UUID格式Idempotency-Key请求头。在单一根事务内复核邀请PENDING、版本、planDigest与DB时钟t<E，直接消费已预占Hold并生成正式预约（不二次扣减库存/配额）。若已过期则安全落EXPIRED并返回409。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = WaitlistAcceptOfferDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "接受邀请成功，正式预约已确认（或同键幂等重放）"),
        @ApiResponse(responseCode = "400", description = "非法字段或缺少Idempotency-Key"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "邀请不存在或不属于当前患者"),
        @ApiResponse(responseCode = "409", description = "邀请已过期/非PENDING、版本或planDigest不符、同键异载荷或规则冲突",
            content = @Content(schema = @Schema(implementation = WaitlistErrorDoc.class))),
        @ApiResponse(responseCode = "503", description = "时钟不确定或服务过载")
    })
    public ResponseEntity<AcceptOfferResult> acceptOffer(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID offerId,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        @RequestBody JsonNode body
    ) {
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        AcceptOfferCommand cmd = parseAccept(body, idemKey);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(service.acceptOffer(actor, tenantId, offerId, cmd));
    }

    @PostMapping("/offers/{offerId}/decline")
    @Operation(
        summary = "患者本人拒绝限时候补邀请（安全释放并重排至队尾）",
        description = "仅PATIENT本人。拒绝后安全撤销本次邀请及临时预占（Hold记REVOKED而非EXPIRED），您的候补登记仍保留并重新排至当前队尾（本释放链路内不再重复向您发出邀请），同时自动向下一位合资格候补者递补。",
        parameters = @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
            schema = @Schema(type = "string", format = "uuid"), description = "UUID幂等键"),
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
            content = @Content(schema = @Schema(implementation = WaitlistDeclineOfferDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "拒绝成功并已触发释放与重排（或同键幂等重放）"),
        @ApiResponse(responseCode = "400", description = "非法字段或缺少Idempotency-Key"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "邀请不存在或不属于当前患者"),
        @ApiResponse(responseCode = "409", description = "邀请非PENDING、版本不符或同键异载荷",
            content = @Content(schema = @Schema(implementation = WaitlistErrorDoc.class)))
    })
    public ResponseEntity<DeclineOfferResult> declineOffer(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID offerId,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader,
        @RequestBody JsonNode body
    ) {
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        DeclineOfferCommand cmd = parseDecline(body, idemKey);
        return ResponseEntity.ok().cacheControl(NO_STORE).body(service.declineOffer(actor, tenantId, offerId, cmd));
    }

    @DeleteMapping("/entries/{entryId}")
    @Operation(
        summary = "患者本人主动退出候补队列",
        description = "仅PATIENT本人。必须通过If-Match请求头传入当前登记版本号，并携带UUID格式Idempotency-Key。退出后登记终止（WITHDRAWN），若存在待接受邀请及临时预占将同事务安全撤销并自动递补下一位。",
        parameters = {
            @Parameter(name = "If-Match", in = ParameterIn.HEADER, required = true,
                schema = @Schema(type = "string"), description = "当前候补登记版本号（例如 \"1\" 或 1）"),
            @Parameter(name = "Idempotency-Key", in = ParameterIn.HEADER, required = true,
                schema = @Schema(type = "string", format = "uuid"), description = "UUID幂等键")
        })
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "退出成功（或同键幂等重放）"),
        @ApiResponse(responseCode = "400", description = "缺少或非法If-Match/Idempotency-Key"),
        @ApiResponse(responseCode = "401", description = "未登录或会话失效"),
        @ApiResponse(responseCode = "403", description = "非PATIENT身份或跨租户"),
        @ApiResponse(responseCode = "404", description = "候补登记不存在或不属于当前患者"),
        @ApiResponse(responseCode = "409", description = "版本陈旧、登记已终态或同键异载荷",
            content = @Content(schema = @Schema(implementation = WaitlistErrorDoc.class)))
    })
    public ResponseEntity<WithdrawEntryResult> withdrawEntry(
        @AuthenticationPrincipal Actor actor,
        @PathVariable UUID tenantId,
        @PathVariable UUID entryId,
        @RequestHeader(name = "If-Match", required = false) String ifMatch,
        @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKeyHeader
    ) {
        long expectedVersion = parseIfMatchVersion(ifMatch);
        UUID idemKey = parseUuidHeader(idempotencyKeyHeader);
        return ResponseEntity.ok().cacheControl(NO_STORE)
            .body(service.withdrawEntry(actor, tenantId, entryId, expectedVersion, idemKey));
    }

    // ---- Exception handlers ----

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<WaitlistErrorDoc> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).cacheControl(NO_STORE)
            .body(new WaitlistErrorDoc("INVALID_INPUT", ex.getMessage()));
    }

    @ExceptionHandler(IdentityService.Denied.class)
    public ResponseEntity<WaitlistErrorDoc> handleDenied() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(NO_STORE)
            .body(new WaitlistErrorDoc("FORBIDDEN", "forbidden"));
    }

    @ExceptionHandler(IdentityService.NotFound.class)
    public ResponseEntity<WaitlistErrorDoc> handleNotFound() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(NO_STORE)
            .body(new WaitlistErrorDoc("NOT_FOUND", "resource not found"));
    }

    @ExceptionHandler(DbPoolOverloadedException.class)
    public ResponseEntity<WaitlistErrorDoc> handleOverload(DbPoolOverloadedException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(NO_STORE)
            .body(new WaitlistErrorDoc("SERVICE_OVERLOADED", ex.getMessage()));
    }

    @ExceptionHandler(HoldException.class)
    public ResponseEntity<WaitlistErrorDoc> handleHoldException(HoldException ex) {
        HttpStatus status = switch (ex.code()) {
            case INVALID_INPUT -> HttpStatus.BAD_REQUEST;
            case UNAUTHORIZED -> HttpStatus.FORBIDDEN;
            case CLOCK_UNCERTAIN, RETRYABLE_LOCK_FAILURE -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.CONFLICT;
        };
        return ResponseEntity.status(status).cacheControl(NO_STORE)
            .body(new WaitlistErrorDoc(ex.code().name(), ex.getMessage()));
    }

    // ---- Strict Parsers ----

    private static CreateEntryCommand parseCreateEntry(JsonNode body, UUID idemKey) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!CREATE_ENTRY_FIELDS.contains(f)) throw new IllegalArgumentException("unknown or forbidden field: " + f);
        });
        String mode = body.has("mode") && !body.get("mode").isNull() ? reqText(body, "mode") : "NEW";
        UUID orderId = (body.has("orderId") && !body.get("orderId").isNull()) ? reqUuid(body, "orderId") : null;
        long orderRev = (body.has("orderRevision") && !body.get("orderRevision").isNull()) ? reqPositiveLong(body, "orderRevision") : 0L;
        if (!"CHANGE".equalsIgnoreCase(mode) && (orderId == null || orderRev < 1)) {
            throw new IllegalArgumentException("orderId and positive orderRevision required for NEW mode");
        }
        UUID appointmentId = (body.has("appointmentId") && !body.get("appointmentId").isNull()) ? reqUuid(body, "appointmentId") : null;
        Long expectedApptVer = (body.has("expectedAppointmentVersion") && !body.get("expectedAppointmentVersion").isNull())
            ? reqPositiveLong(body, "expectedAppointmentVersion") : null;
        List<UUID> targetItemIds = null;
        if (body.has("targetItemIds") && !body.get("targetItemIds").isNull()) {
            JsonNode tArr = body.get("targetItemIds");
            if (!tArr.isArray() || tArr.isEmpty() || tArr.size() > 50) throw new IllegalArgumentException("invalid targetItemIds");
            targetItemIds = new ArrayList<>(tArr.size());
            for (JsonNode n : tArr) {
                if (!n.isTextual()) throw new IllegalArgumentException("targetItemIds element must be UUID string");
                targetItemIds.add(UUID.fromString(n.asText()));
            }
        }
        String improvementMode = (body.has("improvementMode") && !body.get("improvementMode").isNull())
            ? reqText(body, "improvementMode") : null;

        var prefWindows = new LinkedHashMap<UUID, List<TimeInterval>>();
        if (body.has("preferredWindows") && !body.get("preferredWindows").isNull()) {
            JsonNode pwObj = body.get("preferredWindows");
            if (!pwObj.isObject()) throw new IllegalArgumentException("preferredWindows must be object");
            var fields = pwObj.fields();
            while (fields.hasNext()) {
                var f = fields.next();
                UUID iid = UUID.fromString(f.getKey());
                JsonNode arr = f.getValue();
                if (!arr.isArray() || arr.size() > 50) throw new IllegalArgumentException("invalid preferredWindows array");
                var wins = new ArrayList<TimeInterval>(arr.size());
                for (JsonNode wn : arr) {
                    if (!wn.isObject()) throw new IllegalArgumentException("window must be object");
                    wn.fieldNames().forEachRemaining(wf -> {
                        if (!WINDOW_FIELDS.contains(wf)) throw new IllegalArgumentException("unknown window field: " + wf);
                    });
                    wins.add(new TimeInterval(Instant.parse(reqText(wn, "start")), Instant.parse(reqText(wn, "end"))));
                }
                if (!wins.isEmpty()) prefWindows.put(iid, wins);
            }
        }
        var prefEquip = parseUuidMapOfSets(body, "preferredEquipmentIds");
        var prefStaff = parseUuidMapOfSets(body, "preferredStaffIds");
        int noticeSeconds = 0;
        if (body.has("noticeSeconds") && !body.get("noticeSeconds").isNull()) {
            if (!body.get("noticeSeconds").isIntegralNumber()) throw new IllegalArgumentException("noticeSeconds must be integer");
            noticeSeconds = body.get("noticeSeconds").asInt();
        }
        boolean allowSub = false;
        if (body.has("allowSubstitution") && !body.get("allowSubstitution").isNull()) {
            if (!body.get("allowSubstitution").isBoolean()) throw new IllegalArgumentException("allowSubstitution must be boolean");
            allowSub = body.get("allowSubstitution").asBoolean();
        }
        JsonNode condArr = body.get("itemConditions");
        if (condArr == null || !condArr.isArray() || condArr.isEmpty() || condArr.size() > 50) {
            throw new IllegalArgumentException("itemConditions must be non-empty array (1..50)");
        }
        var conds = new ArrayList<ItemCondition>(condArr.size());
        for (JsonNode cn : condArr) {
            if (!cn.isObject()) throw new IllegalArgumentException("itemCondition must be object");
            cn.fieldNames().forEachRemaining(f -> {
                if (!ITEM_COND_FIELDS.contains(f)) throw new IllegalArgumentException("unknown itemCondition field: " + f);
            });
            UUID itemId = reqUuid(cn, "itemId");
            LocalDate earliest = LocalDate.parse(reqText(cn, "earliestDate"));
            LocalDate latest = LocalDate.parse(reqText(cn, "latestDate"));
            JsonNode wArr = cn.get("allowedWindows");
            if (wArr == null || !wArr.isArray() || wArr.isEmpty() || wArr.size() > 50) {
                throw new IllegalArgumentException("allowedWindows must be non-empty array");
            }
            var wins = new ArrayList<TimeInterval>(wArr.size());
            for (JsonNode wn : wArr) {
                if (!wn.isObject()) throw new IllegalArgumentException("window must be object");
                wn.fieldNames().forEachRemaining(f -> {
                    if (!WINDOW_FIELDS.contains(f)) throw new IllegalArgumentException("unknown window field: " + f);
                });
                wins.add(new TimeInterval(Instant.parse(reqText(wn, "start")), Instant.parse(reqText(wn, "end"))));
            }
            Set<UUID> reqEq = parseOptionalUuidSet(cn, "requiredEquipmentIds");
            Set<UUID> reqSt = parseOptionalUuidSet(cn, "requiredStaffIds");
            conds.add(new ItemCondition(itemId, earliest, latest, wins, reqEq, reqSt));
        }
        return new CreateEntryCommand(orderId, orderRev, mode, conds, noticeSeconds, allowSub, idemKey,
            appointmentId, expectedApptVer, targetItemIds, improvementMode, prefWindows, prefEquip, prefStaff);
    }

    private static Map<UUID, Set<UUID>> parseUuidMapOfSets(JsonNode parent, String field) {
        if (!parent.has(field) || parent.get(field).isNull()) return Map.of();
        JsonNode obj = parent.get(field);
        if (!obj.isObject()) throw new IllegalArgumentException(field + " must be object");
        var out = new LinkedHashMap<UUID, Set<UUID>>();
        var it = obj.fields();
        while (it.hasNext()) {
            var f = it.next();
            UUID k = UUID.fromString(f.getKey());
            JsonNode arr = f.getValue();
            if (!arr.isArray() || arr.size() > 50) throw new IllegalArgumentException("invalid " + field + " array");
            var set = new LinkedHashSet<UUID>();
            for (JsonNode u : arr) {
                if (!u.isTextual()) throw new IllegalArgumentException(field + " element must be UUID string");
                set.add(UUID.fromString(u.asText()));
            }
            if (!set.isEmpty()) out.put(k, set);
        }
        return out;
    }

    private static AcceptOfferCommand parseAccept(JsonNode body, UUID idemKey) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!ACCEPT_FIELDS.contains(f)) throw new IllegalArgumentException("unknown field: " + f);
        });
        return new AcceptOfferCommand(reqPositiveLong(body, "expectedVersion"), reqText(body, "planDigest"), idemKey);
    }

    private static DeclineOfferCommand parseDecline(JsonNode body, UUID idemKey) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        body.fieldNames().forEachRemaining(f -> {
            if (!DECLINE_FIELDS.contains(f)) throw new IllegalArgumentException("unknown field: " + f);
        });
        return new DeclineOfferCommand(reqPositiveLong(body, "expectedVersion"), idemKey);
    }

    private static Set<UUID> parseOptionalUuidSet(JsonNode parent, String field) {
        if (!parent.has(field) || parent.get(field).isNull()) return Set.of();
        JsonNode arr = parent.get(field);
        if (!arr.isArray() || arr.size() > 50) throw new IllegalArgumentException("invalid " + field);
        var set = new LinkedHashSet<UUID>();
        for (JsonNode n : arr) {
            if (!n.isTextual()) throw new IllegalArgumentException(field + " element must be UUID string");
            set.add(UUID.fromString(n.asText()));
        }
        return set;
    }

    private static UUID parseUuidHeader(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Idempotency-Key header is required");
        try { return UUID.fromString(raw.trim()); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("invalid Idempotency-Key UUID"); }
    }

    private static long parseIfMatchVersion(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("If-Match version header is required");
        String cleaned = raw.trim().replace("\"", "");
        if (cleaned.startsWith("W/")) cleaned = cleaned.substring(2).replace("\"", "");
        try {
            long v = Long.parseLong(cleaned);
            if (v < 1) throw new IllegalArgumentException("If-Match version must be positive");
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid If-Match version: " + raw);
        }
    }

    private static UUID reqUuid(JsonNode n, String field) {
        String s = reqText(n, field);
        try { return UUID.fromString(s); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("invalid UUID for " + field); }
    }

    private static long reqPositiveLong(JsonNode n, String field) {
        if (!n.has(field) || !n.get(field).isIntegralNumber()) throw new IllegalArgumentException("integer required: " + field);
        long v = n.get(field).asLong();
        if (v < 1) throw new IllegalArgumentException("positive integer required: " + field);
        return v;
    }

    private static String reqText(JsonNode n, String field) {
        if (!n.has(field) || !n.get(field).isTextual() || n.get(field).asText().isBlank()) {
            throw new IllegalArgumentException("non-blank string required: " + field);
        }
        return n.get(field).asText();
    }

    // ---- OpenAPI Doc Schemas ----

    @Schema(name = "WaitlistErrorDoc", description = "候补接口结构化错误响应")
    public record WaitlistErrorDoc(String code, String reason) {}

    @Schema(name = "WaitlistItemConditionDoc", description = "单检查项候补检索条件")
    public record WaitlistItemConditionDoc(
        UUID itemId, LocalDate earliestDate, LocalDate latestDate,
        List<Map<String, String>> allowedWindows,
        List<UUID> requiredEquipmentIds, List<UUID> requiredStaffIds) {}

    @Schema(name = "WaitlistCreateEntryDoc", description = "患者本人新单或已有预约候补登记请求体（NEW / CHANGE）")
    public record WaitlistCreateEntryDoc(
        UUID orderId, long orderRevision, String mode,
        List<WaitlistItemConditionDoc> itemConditions,
        int noticeSeconds, boolean allowSubstitution,
        UUID appointmentId, Long expectedAppointmentVersion, List<UUID> targetItemIds,
        String improvementMode,
        Map<String, List<Map<String, String>>> preferredWindows,
        Map<String, List<UUID>> preferredEquipmentIds,
        Map<String, List<UUID>> preferredStaffIds) {}

    @Schema(name = "WaitlistAcceptOfferDoc", description = "患者本人接受限时候补邀请请求体")
    public record WaitlistAcceptOfferDoc(long expectedVersion, String planDigest) {}

    @Schema(name = "WaitlistDeclineOfferDoc", description = "患者本人拒绝限时候补邀请请求体（拒绝后重排至队尾，本链不再重邀）")
    public record WaitlistDeclineOfferDoc(long expectedVersion) {}
}
