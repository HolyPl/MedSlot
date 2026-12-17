package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.*;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.media.*;
import io.swagger.v3.oas.annotations.responses.*;
import java.util.*;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("identity") @RequestMapping("/api/tenants/{tenantId}")
@io.swagger.v3.oas.annotations.tags.Tag(name="合法任务单与发布规则",description="仅ADMIN。身份来自服务端会话；患者及Agent不得开具检查。草稿与不可变发布内容分离，采用决策014。")
@ApiResponses({@ApiResponse(responseCode="400",description="字段/预算/格式非法"),
    @ApiResponse(responseCode="401",description="缺少或失效会话"),@ApiResponse(responseCode="403",description="越权或跨租户"),
    @ApiResponse(responseCode="404",description="同租户对象不存在"),
    @ApiResponse(responseCode="409",description="陈旧版本、未发布/未完整配置、硬依赖不闭合或检查集合变更"),
    @ApiResponse(responseCode="503",description="数据库时钟不可判定或服务过载（CLOCK_UNCERTAIN/DB_POOL_EXHAUSTED）")})
public class ExamOrderController {
    private final IdentityService service;private final ObjectMapper mapper;
    public ExamOrderController(IdentityService service,ObjectMapper mapper){this.service=service;this.mapper=mapper;}
    @Schema(name="ExamRulePublication")
    public record PublishInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",description="当前项目共享草稿版本") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minLength=1,maxLength=500,description="发布修改原因") String changeReason){}
    @Schema(name="LegalOrderItemInput")
    public record ItemInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="请求内唯一UUID，成功录入后成为不可变itemId") UUID id,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID examItemId,
        @ArraySchema(maxItems=100,uniqueItems=true,schema=@Schema(type="string",format="uuid"))
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="明确指定同一任务单的具体前置itemId；每种规则要求的前置检查恰好一个，不能按名称猜测") List<UUID> prerequisiteItemIds){}
    @Schema(name="LegalExamOrderCreate")
    public record CreateInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="客户端预生成并保留的任务单UUID；重复ID返回409，未知结果可按此ID查询核对") UUID id,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID patientId,
        @ArraySchema(minItems=1,maxItems=100,schema=@Schema(implementation=ItemInput.class))
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) List<ItemInput> items){}
    @Schema(name="LegalExamOrderRuleRefresh")
    public record RefreshInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedRevision,
        @ArraySchema(minItems=1,maxItems=100,schema=@Schema(implementation=ItemInput.class))
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="必须保留原有全部itemId/examItemId，只能重绑规则及明确前置条目") List<ItemInput> items){}
    @Schema(name="PublishedExamRule")
    public record RuleView(UUID id,UUID examItemId,long sourceVersion,int formatVersion,
        @Schema(description="不可变快照，格式由formatVersion辨别。格式1历史内容保留；格式2新增bookingPolicy和consumableNeeds。bookingPolicy为null表示尚未配置，不能正式消费为无限规则。") JsonNode payload,
        @Schema(description="UTF-8 PostgreSQL jsonb规范文本的SHA-256摘要，供权威事务核对，客户端勿自行按JSON属性顺序重算") String digest,
        UUID publishedBy,Instant effectiveAt,String changeReason){}
    @Schema(name="LegalOrderItem")
    public record ItemView(UUID id,UUID examItemId,RuleView rule,List<OrderDependency> prerequisites){}
    @Schema(name="LegalExamOrder")
    public record OrderView(UUID id,UUID tenantId,UUID patientId,UUID createdBy,Instant createdAt,long revision,
        UUID revisedBy,Instant revisedAt,
        @Schema(description="仅表示本修订为最新且全部引用仍为当前发布版本；不是已预约/未履行/容量可用证明。新版本生效后旧引用正式提交409。") boolean currentRules,
        List<ItemView> items){}
    private RuleView view(RuleSnapshot s){
        try{return new RuleView(s.id(),s.examItemId(),s.sourceVersion(),s.formatVersion(),mapper.readTree(s.payload()),s.digest(),s.publishedBy(),s.effectiveAt(),s.changeReason());}
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("invalid persisted rule snapshot",e);}
    }
    private OrderView view(ExamOrder o){return new OrderView(o.id(),o.tenantId(),o.patientId(),o.createdBy(),o.createdAt(),o.revision(),o.revisedBy(),o.revisedAt(),o.currentRules(),
        o.items().stream().map(i->new ItemView(i.id(),i.examItemId(),view(i.rule()),i.prerequisites())).toList());}
    private static void fields(JsonNode b,String... names){
        if(b==null || !b.isObject() || b.size()!=names.length)throw new IllegalArgumentException();
        for(var n:names)if(!b.hasNonNull(n))throw new IllegalArgumentException();
    }
    private static UUID uuid(JsonNode b){if(b==null || !b.isTextual())throw new IllegalArgumentException();return UUID.fromString(b.textValue());}
    private static long version(JsonNode b){if(b==null || !b.isIntegralNumber() || !b.canConvertToLong() || b.longValue()<1)throw new IllegalArgumentException();return b.longValue();}
    private static List<OrderItemInput> inputs(JsonNode values){
        if(!values.isArray() || values.isEmpty() || values.size()>100)throw new IllegalArgumentException();
        var items=new ArrayList<OrderItemInput>();
        for(var v:values){fields(v,"id","examItemId","prerequisiteItemIds");
            var deps=v.get("prerequisiteItemIds");if(!deps.isArray() || deps.size()>100)throw new IllegalArgumentException();
            var keys=new ArrayList<UUID>();deps.forEach(d->keys.add(uuid(d)));
            items.add(new OrderItemInput(uuid(v.get("id")),uuid(v.get("examItemId")),List.copyOf(keys)));}
        return List.copyOf(items);
    }
    @PostMapping("/exam-items/{examId}/rules") @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary="发布不可变检查规则",description="ADMIN发布立即生效，记录数据库时间、发布人和修改原因。时长/需求/四类偏移/非空合法策略须完整。同一源版本再次发布409；草稿编辑不影响已发布引用。新发布使未确认旧任务/Plan/Hold正式提交发生版本冲突；不自动取消已确认预约。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=PublishInput.class))))
    @ApiResponse(responseCode="201",description="不可变规则已发布")
    public RuleView publish(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID examId,@RequestBody JsonNode b){
        fields(b,"expectedVersion","changeReason");if(!b.get("changeReason").isTextual())throw new IllegalArgumentException();
        return view(service.publishExamRule(a,tenantId,examId,version(b.get("expectedVersion")),b.get("changeReason").textValue()));
    }
    @GetMapping("/exam-items/{examId}/rules") @Operation(summary="查询检查规则发布历史",description="仅ADMIN，按源版本倒序；limit为1至100，offset为0至10000。不会返回未发布草稿。")
    public List<RuleView> history(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID examId,
        @RequestParam(defaultValue="20") int limit,@RequestParam(defaultValue="0") int offset){return service.examRuleHistory(a,tenantId,examId,limit,offset).stream().map(this::view).toList();}
    @GetMapping("/exam-rules/{ruleRef}") @Operation(summary="读取精确不可变规则引用",description="仅ADMIN，同租户精确ruleRef读取；旧版本仍可审阅，不表示允许新承诺。")
    public RuleView rule(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID ruleRef){return view(service.examRule(a,tenantId,ruleRef));}
    @PostMapping("/exam-orders") @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary="授权录入合法待检查任务单",description="仅ADMIN为同租户患者录入1至100个稳定条目，自动绑定当前发布规则。每项硬前置必须通过具体itemId闭合，重复检查不能猜测；全部写入原子。请求id预生成并保留，重复id为409而非重放成功；未知POST结果按原id查询核对，不能换id盲目重开。无患者或Agent开单权限，不执行预约。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=CreateInput.class))))
    @ApiResponse(responseCode="201",description="任务单整体录入成功")
    public OrderView create(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@RequestBody JsonNode b){fields(b,"id","patientId","items");return view(service.createExamOrder(a,tenantId,uuid(b.get("id")),uuid(b.get("patientId")),inputs(b.get("items"))));}
    @GetMapping("/exam-orders/{orderId}") @Operation(summary="读取任务单及规则修订",description="仅ADMIN。省略revision取最新，指定正整数读取完整历史。没有修改/删除检查集合接口；currentRules不是预约状态。")
    public OrderView read(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID orderId,@RequestParam(required=false) Long revision){return view(service.examOrder(a,tenantId,orderId,revision));}
    @PostMapping("/exam-orders/{orderId}/rule-refresh")
    @Operation(summary="授权刷新任务单规则绑定",description="仅ADMIN，expectedRevision竞争一胜，其余409。完整保留itemId/examItemId和检查数量；重绑当前发布规则并明确具体前置，新增修订而非覆盖历史。旧Plan需重新生成并获得适用确认，不修改已确认预约事实。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=RefreshInput.class))))
    public OrderView refresh(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID orderId,@RequestBody JsonNode b){fields(b,"expectedRevision","items");return view(service.refreshExamOrderRules(a,tenantId,orderId,version(b.get("expectedRevision")),inputs(b.get("items"))));}
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
