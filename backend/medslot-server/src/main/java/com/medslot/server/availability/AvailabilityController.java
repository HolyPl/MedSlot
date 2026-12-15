package com.medslot.server.availability;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.availability.ResourceSearchRequest;
import com.medslot.infrastructure.availability.ResourceSearchResponse.ResourceSearchResult;
import com.medslot.infrastructure.availability.ResourceSearchService;
import com.medslot.infrastructure.availability.ResourceSearchUnavailable;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.CalendarResourceKind;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("identity") @RequestMapping("/api/tenants/{tenantId}")
@Tag(name="资源检索诊断",description="仅ADMIN只读诊断。阶段I仅返回配置快照与配置允许的起点闭区间（coverage=CONFIGURATION_ONLY,status=UNKNOWN）；不是availableSlots、Plan、Hold或预约成功。患者查询权限、客户端身份/余额/sourceCoverage字段均不接受。")
public class AvailabilityController {
    private final ResourceSearchService service;

    public AvailabilityController(ResourceSearchService service) { this.service = service; }

    @Schema(name="ResourceSearchItemInput")
    public record ItemDoc(
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="任务单内不可变条目ID") UUID itemId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="该条目绑定的精确发布规则引用") UUID ruleRef,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="发布快照规范文本的SHA-256小写hex，必须与绑定一致") String ruleDigest,
        @ArraySchema(maxItems=100,uniqueItems=true,schema=@Schema(type="string",format="uuid"))
        @Schema(description="可选，逐item指定设备集合；提供时必须精确匹配冻结策略原组合或显式许可定向替代后的设备集合",nullable=true) List<UUID> equipmentIds,
        @ArraySchema(maxItems=100,uniqueItems=true,schema=@Schema(type="string",format="uuid"))
        @Schema(description="可选，逐item指定人员资源集合；提供时必须精确匹配冻结策略原组合或显式许可定向替代后的人员集合",nullable=true) List<UUID> staffResourceIds
    ) {}
    @Schema(name="ResourceSearchSubstitutionInput")
    public record SubstitutionDoc(
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="原组合ID") UUID combinationId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,allowableValues={"EQUIPMENT","STAFF"},description="仅设备或人员，不支持房间替代") String resourceKind,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID sourceId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID targetId
    ) {}
    @Schema(name="ResourceSearchInput")
    public record RequestDoc(
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="同租户任务单ID") UUID orderId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",description="任务单当前修订；陈旧409") long expectedRevision,
        @ArraySchema(minItems=1,maxItems=20,schema=@Schema(implementation=ItemDoc.class))
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="必须完整覆盖该修订全部itemId/ruleRef/ruleDigest，不允许删检查绕过上限或预算") List<ItemDoc> items,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="患者可到场绝对UTC窗口起点；微秒精度；与服务/患者完整占用均须包含在窗口内") Instant windowStart,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="窗口终点，半开[start,end)；跨度不超过168小时技术预算") Instant windowEnd,
        @ArraySchema(maxItems=100,uniqueItems=true,schema=@Schema(implementation=SubstitutionDoc.class))
        @Schema(description="显式许可的定向替代四元组集合，默认空；每项必须存在于本单冻结策略，不能反向/传递/按名称推断") List<SubstitutionDoc> allowedSubstitutions
    ) {}

    private static final Set<String> ROOT_FIELDS = Set.of("orderId", "expectedRevision", "items", "windowStart", "windowEnd", "allowedSubstitutions");
    private static final Set<String> ITEM_FIELDS = Set.of("itemId", "ruleRef", "ruleDigest", "equipmentIds", "staffResourceIds");
    private static final Set<String> SUBSTITUTION_FIELDS = Set.of("combinationId", "resourceKind", "sourceId", "targetId");

    @PostMapping("/resource-search")
    @Operation(summary="只读检索配置起点域并报告缺失权威来源",description="仅ADMIN。同一连接REPEATABLE READ+READ ONLY短快照读取可信身份、任务单精确规则发布与当前配置，事务外执行有界组合/替代/容量unit/偏移闭起点域计算。返回coverage=CONFIGURATION_ONLY、status=UNKNOWN、缺失权威来源sourceCoverage、配置候选及预算限制；不是availableSlots/Plan/Hold或预约成功，配置域为空不代表全局业务无解。无写入副作用。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=RequestDoc.class))))
    @ApiResponses({
        @ApiResponse(responseCode="200",description="只读诊断完成；含UNKNOWN/INCOMPLETE亦为200。不是预约成功或可承诺时段"),
        @ApiResponse(responseCode="400",description="字段缺失/未知/类型错误、重复项、超20项、window非法/超微秒/跨度>168小时或选择格式非法"),
        @ApiResponse(responseCode="401",description="缺少或失效会话"),
        @ApiResponse(responseCode="403",description="非ADMIN或跨租户"),
        @ApiResponse(responseCode="404",description="同租户订单或条目不存在"),
        @ApiResponse(responseCode="409",description="修订陈旧、发布引用变化、摘要不符或指定组合/定向替代不属于冻结策略"),
        @ApiResponse(responseCode="503",description="真实数据库/快照读取失败、读取超时、规则生效时钟不可判定，或无法在响应字节/计算预算内形成最小合法响应（无业务体）；绝不伪装为空配置域或READY，也不输出超限200或截断JSON")})
    public ResourceSearchResult search(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@RequestBody JsonNode body) {
        return service.search(actor, tenantId, parse(body));
    }

    private static ResourceSearchRequest.Request parse(JsonNode body) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException();
        Set<String> names = new HashSet<>();
        body.fieldNames().forEachRemaining(names::add);
        if (!ROOT_FIELDS.containsAll(names)) throw new IllegalArgumentException();
        for (var required : List.of("orderId", "expectedRevision", "items", "windowStart", "windowEnd")) {
            if (!body.has(required)) throw new IllegalArgumentException();
        }
        for (var name : names) if (body.get(name).isNull()) throw new IllegalArgumentException();
        UUID orderId = uuid(body.get("orderId"));
        long expectedRevision = positiveLong(body.get("expectedRevision"));
        var itemsNode = body.get("items");
        if (!itemsNode.isArray()) throw new IllegalArgumentException();
        var items = new ArrayList<ResourceSearchRequest.Item>();
        for (var node : itemsNode) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException();
            Set<String> itemNames = new HashSet<>();
            node.fieldNames().forEachRemaining(itemNames::add);
            if (!ITEM_FIELDS.containsAll(itemNames)) throw new IllegalArgumentException();
            for (var required : List.of("itemId", "ruleRef", "ruleDigest")) {
                if (!node.has(required) || node.get(required).isNull()) throw new IllegalArgumentException();
            }
            UUID itemId = uuid(node.get("itemId"));
            UUID ruleRef = uuid(node.get("ruleRef"));
            String ruleDigest = text(node.get("ruleDigest"));
            List<UUID> equipmentIds = node.has("equipmentIds") ? optionalUuidList(node.get("equipmentIds")) : null;
            List<UUID> staffResourceIds = node.has("staffResourceIds") ? optionalUuidList(node.get("staffResourceIds")) : null;
            items.add(new ResourceSearchRequest.Item(itemId, ruleRef, ruleDigest, equipmentIds, staffResourceIds));
        }
        Instant windowStart = instant(body.get("windowStart"));
        Instant windowEnd = instant(body.get("windowEnd"));
        var substitutions = new ArrayList<ResourceSearchRequest.Substitution>();
        if (body.has("allowedSubstitutions")) {
            var subsNode = body.get("allowedSubstitutions");
            if (!subsNode.isArray()) throw new IllegalArgumentException();
            for (var node : subsNode) {
                if (node == null || !node.isObject()) throw new IllegalArgumentException();
                Set<String> subNames = new HashSet<>();
                node.fieldNames().forEachRemaining(subNames::add);
                if (!SUBSTITUTION_FIELDS.containsAll(subNames)) throw new IllegalArgumentException();
                for (var required : SUBSTITUTION_FIELDS) {
                    if (!node.has(required) || node.get(required).isNull()) throw new IllegalArgumentException();
                }
                String kindText = text(node.get("resourceKind"));
                if (!kindText.equals("EQUIPMENT") && !kindText.equals("STAFF")) throw new IllegalArgumentException();
                substitutions.add(new ResourceSearchRequest.Substitution(uuid(node.get("combinationId")),
                    CalendarResourceKind.valueOf(kindText), uuid(node.get("sourceId")), uuid(node.get("targetId"))));
            }
        }
        return new ResourceSearchRequest.Request(orderId, expectedRevision, items, windowStart, windowEnd, substitutions);
    }
    private static UUID uuid(JsonNode node) {
        if (node == null || !node.isTextual()) throw new IllegalArgumentException();
        try { return UUID.fromString(node.textValue()); } catch (IllegalArgumentException invalid) { throw new IllegalArgumentException(); }
    }
    private static long positiveLong(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 1) throw new IllegalArgumentException();
        return node.longValue();
    }
    private static String text(JsonNode node) {
        if (node == null || !node.isTextual()) throw new IllegalArgumentException();
        return node.textValue();
    }
    private static Instant instant(JsonNode node) {
        if (node == null || !node.isTextual()) throw new IllegalArgumentException();
        try { return Instant.parse(node.textValue()); } catch (DateTimeException invalid) { throw new IllegalArgumentException(); }
    }
    private static List<UUID> optionalUuidList(JsonNode node) {
        if (node == null || !node.isArray()) throw new IllegalArgumentException();
        var values = new ArrayList<UUID>();
        for (var element : node) values.add(uuid(element));
        return values;
    }

    @ExceptionHandler({IllegalArgumentException.class, DateTimeException.class}) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid() {}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied() {}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing() {}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict() {}
    @ExceptionHandler({ResourceSearchUnavailable.class, IdentityService.SnapshotUnavailable.class,
        IdentityService.SnapshotDeadlineExceeded.class, IdentityService.ClockUncertain.class, DataAccessException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE) void unavailable() {}
}
