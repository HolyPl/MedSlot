package com.medslot.server.agent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.agent.PatientTimePreferenceService;
import com.medslot.infrastructure.agent.PatientTimePreferenceService.PreferenceException;
import com.medslot.infrastructure.agent.PatientTimePreferenceService.PreferenceView;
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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * D-M08-07 r1 §3.1: Single-path PATIENT-self controller for the non-clinical time-of-day
 * booking display preference ({@code GET / PUT / DELETE /api/tenants/{tenantId}/preferences/time-of-day}).
 *
 * <p>Registered ONLY when {@code medslot.agent.ro-stream.enabled=true} (default OFF).
 * Never accepts client-supplied tenant/patient/actor; enforces {@code Cache-Control: no-store}
 * and strong ETag version preconditions; never logs preference values.
 */
@RestController
@Profile("identity")
@ConditionalOnProperty(name = "medslot.agent.ro-stream.enabled", havingValue = "true", matchIfMissing = false)
@RequestMapping("/api/tenants/{tenantId}/preferences/time-of-day")
@Tag(name = "智能预约本人时段偏好", description = "仅PATIENT本人显式同意后保存上午/下午这一项非临床展示偏好；默认关闭，不限制可约时段、不从对话自动学习、不授予任何交易权限。")
public final class PatientTimePreferenceController {

    private static final int MAX_BODY_BYTES = 4_096;

    private static final ObjectMapper STRICT_MAPPER = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Schema(name = "TimeOfDayPreferencePutRequest", description = "保存、修改或重新启用本人时段偏好请求体（须显式同意）")
    public record TimeOfDayPreferencePutRequest(
        @Schema(description = "当前偏好乐观锁版本号（无记录时为\"0\"）", requiredMode = Schema.RequiredMode.REQUIRED, example = "0")
        String expectedVersion,
        @Schema(description = "偏好时段（按机构当地服务开始时刻）", requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"MORNING", "AFTERNOON"}, example = "MORNING")
        String value,
        @Schema(description = "本人本次显式同意保存/更新/重新启用", requiredMode = Schema.RequiredMode.REQUIRED, example = "true")
        Boolean consent
    ) {}

    @Schema(name = "TimeOfDayPreferenceResponse", description = "本人时段偏好权威状态响应")
    public record TimeOfDayPreferenceResponse(
        @Schema(description = "偏好状态", requiredMode = Schema.RequiredMode.REQUIRED, allowableValues = {"UNSET", "ACTIVE", "REVOKED", "DELETED"}, example = "ACTIVE")
        String state,
        @Schema(description = "当前生效偏好值（非ACTIVE时为null）", nullable = true, allowableValues = {"MORNING", "AFTERNOON"}, example = "MORNING")
        String value,
        @Schema(description = "十进制字符串版本号（无记录为\"0\"）", requiredMode = Schema.RequiredMode.REQUIRED, example = "1")
        String version,
        @Schema(description = "最近更新时间（无记录为null）", nullable = true)
        java.time.Instant updatedAt,
        @Schema(description = "偏好规则与边界说明", requiredMode = Schema.RequiredMode.REQUIRED)
        String usageNotice
    ) {}

    @Schema(name = "TimeOfDayPreferenceErrorResponse", description = "脱敏错误响应")
    public record PreferenceErrorResponse(String code, String message) {}

    private final PatientTimePreferenceService service;

    public PatientTimePreferenceController(PatientTimePreferenceService service) {
        this.service = Objects.requireNonNull(service, "service");
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "查询本人时段偏好", description = "无记录返回200 UNSET且version=\"0\"；返回强ETag与Cache-Control: no-store。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "当前本人偏好状态",
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TimeOfDayPreferenceResponse.class)),
            headers = @Header(name = "ETag", description = "强版本ETag（十进制整数加双引号）")),
        @ApiResponse(responseCode = "401", description = "未认证或会话已失效", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "403", description = "非PATIENT本人或跨租户", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class)))
    })
    public ResponseEntity<?> get(@PathVariable UUID tenantId, Authentication auth) {
        try {
            PreferenceView view = service.getPreference(extractActor(auth), tenantId);
            return okWithEtag(view);
        } catch (PreferenceException ex) {
            return error(ex);
        }
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
        summary = "保存、修改或重新启用本人时段偏好",
        description = "首次、修改与重新启用均须携带consent=true与expectedVersion；旧版本返回409冲突。禁止由对话或模型代发。",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TimeOfDayPreferencePutRequest.class))
        )
    )
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "已保存并递增版本",
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TimeOfDayPreferenceResponse.class)),
            headers = @Header(name = "ETag", description = "新强版本ETag")),
        @ApiResponse(responseCode = "400", description = "缺少同意、非法枚举、未知字段或重复键", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "401", description = "未认证或会话已失效", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "403", description = "非PATIENT本人或跨租户", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "409", description = "版本冲突，请先GET核对", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "413", description = "请求体超过4 KiB限制", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class)))
    })
    public ResponseEntity<?> put(
        @PathVariable UUID tenantId,
        HttpServletRequest req,
        Authentication auth
    ) {
        try {
            byte[] body = readBoundedBody(req);
            TimeOfDayPreferencePutRequest dto = parseStrictPut(body);
            PreferenceView view = service.putPreference(
                extractActor(auth), tenantId, dto.expectedVersion(), dto.value(), dto.consent());
            return okWithEtag(view);
        } catch (PreferenceException ex) {
            return error(ex);
        }
    }

    @DeleteMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "撤销或删除本人时段偏好", description = "必须提供强ETag请求头If-Match及query参数mode=REVOKE或DELETE。清空当前值并保留最小防复活版本墓碑。")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "已撤销或删除并递增版本",
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TimeOfDayPreferenceResponse.class)),
            headers = @Header(name = "ETag", description = "新强版本ETag")),
        @ApiResponse(responseCode = "400", description = "If-Match格式非法或mode无效", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "401", description = "未认证或会话已失效", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "403", description = "非PATIENT本人或跨租户", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "412", description = "If-Match版本失配", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class))),
        @ApiResponse(responseCode = "428", description = "缺少If-Match请求头", content = @Content(schema = @Schema(implementation = PreferenceErrorResponse.class)))
    })
    public ResponseEntity<?> delete(
        @PathVariable UUID tenantId,
        @Parameter(description = "强版本ETag，如 \"2\"", required = true)
        @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
        @Parameter(description = "操作模式：REVOKE（撤销停用）或 DELETE（删除清值留墓碑）", required = true)
        @RequestParam(value = "mode", required = false) String mode,
        Authentication auth
    ) {
        try {
            PreferenceView view = service.deletePreference(extractActor(auth), tenantId, ifMatch, mode);
            return okWithEtag(view);
        } catch (PreferenceException ex) {
            return error(ex);
        }
    }

    private static Actor extractActor(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof Actor actor)) {
            throw new PreferenceException(401, "UNAUTHENTICATED", "Patient authentication required");
        }
        return actor;
    }

    private static ResponseEntity<TimeOfDayPreferenceResponse> okWithEtag(PreferenceView view) {
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .eTag("\"" + view.version() + "\"")
            .body(new TimeOfDayPreferenceResponse(
                view.state().name(), view.value(), view.version(), view.updatedAt(), view.usageNotice()));
    }

    private static ResponseEntity<PreferenceErrorResponse> error(PreferenceException ex) {
        return ResponseEntity.status(ex.status())
            .cacheControl(CacheControl.noStore())
            .body(new PreferenceErrorResponse(ex.code(), ex.getMessage()));
    }

    private static byte[] readBoundedBody(HttpServletRequest req) {
        try (InputStream in = req.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new PreferenceException(413, "PAYLOAD_TOO_LARGE", "Request body exceeds 4 KiB");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new PreferenceException(400, "INVALID_BODY", "Failed to read request body");
        }
    }

    private static TimeOfDayPreferencePutRequest parseStrictPut(byte[] body) {
        if (body == null || body.length == 0) {
            throw new PreferenceException(400, "INVALID_JSON", "Request body is required");
        }
        try {
            String raw = new String(body, StandardCharsets.UTF_8);
            var root = STRICT_MAPPER.readTree(raw);
            if (root == null || !root.isObject()) {
                throw new PreferenceException(400, "INVALID_JSON", "Request body must be a JSON object");
            }
            var allowed = java.util.Set.of("expectedVersion", "value", "consent");
            var fieldNames = root.fieldNames();
            while (fieldNames.hasNext()) {
                if (!allowed.contains(fieldNames.next())) {
                    throw new PreferenceException(400, "INVALID_JSON", "Unknown field in request body");
                }
            }
            var expNode = root.get("expectedVersion");
            var valNode = root.get("value");
            var conNode = root.get("consent");
            // D-M08-08 §1.3: Enforce raw JSON scalar types (reject string "true", int 1, numeric expectedVersion).
            if (expNode == null || !expNode.isTextual()) {
                throw new PreferenceException(400, "INVALID_EXPECTED_VERSION", "expectedVersion must be a JSON string");
            }
            if (valNode == null || !valNode.isTextual()) {
                throw new PreferenceException(400, "INVALID_PREFERENCE_VALUE", "value must be a JSON string");
            }
            if (conNode == null || !conNode.isBoolean()) {
                throw new PreferenceException(400, "EXPLICIT_CONSENT_REQUIRED", "consent must be a JSON boolean");
            }
            return new TimeOfDayPreferencePutRequest(expNode.textValue(), valNode.textValue(), conNode.booleanValue());
        } catch (PreferenceException pe) {
            throw pe;
        } catch (Exception ex) {
            throw new PreferenceException(400, "INVALID_JSON", "Malformed JSON or unknown/duplicate field");
        }
    }
}
