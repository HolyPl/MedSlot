package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import com.medslot.infrastructure.identity.ResourceConfiguration.*;
import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.media.*;
import io.swagger.v3.oas.annotations.responses.*;
import java.util.*;
import java.time.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("identity") @RequestMapping("/api/tenants/{tenantId}")
@io.swagger.v3.oas.annotations.tags.Tag(name="预约与资源配置",description="仅ADMIN，可信会话与同租户授权。配置不是可用余额、正式预约或实际使用状态。")
@ApiResponses({@ApiResponse(responseCode="400",description="字段、类型、时区、日期或数量非法"),@ApiResponse(responseCode="401",description="未认证或会话失效"),
    @ApiResponse(responseCode="403",description="越权或跨租户"),@ApiResponse(responseCode="404",description="对象或配额定义尚不存在，不能当无限额度"),
    @ApiResponse(responseCode="409",description="陈旧版本、重复身份、缩减/重置/转移定义或规则冲突")})
public class BookingResourceController {
    private final IdentityService service;
    public BookingResourceController(IdentityService service){this.service=service;}
    @Schema(name="ExamBookingPolicyReplace")
    public record PolicyInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) BookingRules rules){}
    @Schema(name="ResourceCapacityIncrease")
    public record CapacityInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",maximum="100",description="固定独占单元数，只允许保持或增加；人员始终为1，不支持动态容量曲线") int unitCount){}
    @Schema(name="ConsumableDefinitionCreate")
    public record ConsumableInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="预生成UUID，重复409，未知结果按原id查询") UUID id,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID departmentId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,pattern="^[a-z][a-z0-9-]{1,31}$") String code,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,maxLength=120,minLength=1) String name,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,maxLength=32,minLength=1) String quantityUnit,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",maximum="2147483647",description="不可覆盖的初始库存定义，不是当前可用量；真实预留/消耗由权威流水计量") int initialQuantity){}
    @Schema(name="ExamConsumablesReplace")
    public record NeedsInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="完整替换，空数组表示无需消耗型资源")
        @ArraySchema(maxItems=100,schema=@Schema(implementation=ConsumableNeed.class)) List<ConsumableNeed> needs){}
    @Schema(name="ResourceQuotaDefinitionPut")
    public record QuotaInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",description="首次定义为0，更新为当前桶version") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="IANA时区，首次定义后不可更改；业务日按检查服务开始归属") String zoneId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",maximum="1000000000",description="普通通道额度，不含预留通道") int generalCapacity,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",maximum="1000000000",description="预留通道额度，总量=普通+预留；不是总量之外再加的额外余额。配置不能把预留转普通或重置已使用量") int reservedCapacity){}
    private static void fields(JsonNode b,String... keys){if(b==null || !b.isObject() || b.size()!=keys.length)throw new IllegalArgumentException();for(var k:keys)if(!b.hasNonNull(k))throw new IllegalArgumentException();}
    private static long number(JsonNode b,String field){var v=b.path(field);if(!v.isIntegralNumber() || !v.canConvertToLong())throw new IllegalArgumentException();return v.longValue();}
    private static int integer(JsonNode b,String field){var v=b.path(field);if(!v.isIntegralNumber() || !v.canConvertToInt())throw new IllegalArgumentException();return v.intValue();}
    private static String text(JsonNode b,String field){if(!b.path(field).isTextual())throw new IllegalArgumentException();return b.get(field).textValue();}
    private static boolean flag(JsonNode b,String field){if(!b.path(field).isBoolean())throw new IllegalArgumentException();return b.get(field).booleanValue();}
    private static UUID uuid(JsonNode b,String field){return UUID.fromString(text(b,field));}
    private static BookingRules rules(JsonNode b){
        fields(b,"zoneId","firstDate","lastDate","minLeadSeconds","maxLeadSeconds","cancellationAllowed","cancellationNoticeSeconds","rescheduleAllowed","rescheduleNoticeSeconds","waitlistAllowed","existingBookingWaitlistAllowed","invitationTtlSeconds","waitlistNoticeSeconds","waitlistOrder");
        return new BookingRules(text(b,"zoneId"),LocalDate.parse(text(b,"firstDate")),LocalDate.parse(text(b,"lastDate")),integer(b,"minLeadSeconds"),integer(b,"maxLeadSeconds"),
            flag(b,"cancellationAllowed"),integer(b,"cancellationNoticeSeconds"),flag(b,"rescheduleAllowed"),integer(b,"rescheduleNoticeSeconds"),flag(b,"waitlistAllowed"),
            flag(b,"existingBookingWaitlistAllowed"),integer(b,"invitationTtlSeconds"),integer(b,"waitlistNoticeSeconds"),WaitlistOrder.valueOf(text(b,"waitlistOrder")));
    }
    @GetMapping("/exam-items/{examId}/booking-policy") @Operation(summary="读取检查项目预约规则草稿",description="仅ADMIN。configured=false时rules=null，不推定任何提前期、允许条件或候补默认。项目共享version；正式消费读取发布快照。")
    public BookingPolicy policy(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID examId){return service.bookingPolicy(a,tenantId,examId);}
    @PutMapping("/exam-items/{examId}/booking-policy")
    @Operation(summary="配置预约、取消改约及候补规则",description="仅ADMIN完整替换。日期首尾包含，按zoneId解析服务开始日期；提前期以提交锁内DB时间比较，单位整数秒，边界相等允许。取消/原约改约截止分别相对原服务开始，新改约时段还须通过预约窗口。候补是否允许、已有预约资格、通知期、邀请期限、顺序全部显式配置；只交付规则，不执行候补算法/邀请。共享version竞争409，改草稿不影响已发布规则。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=PolicyInput.class))))
    public BookingPolicy replace(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID examId,@RequestBody JsonNode b){fields(b,"expectedVersion","rules");return service.replaceBookingPolicy(a,tenantId,examId,number(b,"expectedVersion"),rules(b.get("rules")));}
    @GetMapping("/resources/{kind}/{resourceId}/capacity") @Operation(summary="查询稳定资源容量单元",description="仅ADMIN。第一单元ID保持物理资源ID，单元身份不可删除/重编号。unitCount=1为独占，更多为固定容量；同一物理资源的日历/资质/维护仍约束全部单元。不是占用或可用性查询。")
    public ResourceCapacity capacity(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable CalendarResourceKind kind,@PathVariable UUID resourceId){return service.resourceCapacity(a,tenantId,kind,resourceId);}
    @PutMapping("/resources/{kind}/{resourceId}/capacity")
    @Operation(summary="配置固定资源容量",description="仅ADMIN，复用物理资源version；保持或增加至100个独占单元，STAFF仅1。减少409，不能通过重新编号删除旧占用。真实占用须按unitId由A权威交易约束；本接口不制造空闲状态。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=CapacityInput.class))))
    public ResourceCapacity capacityPut(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable CalendarResourceKind kind,@PathVariable UUID resourceId,@RequestBody JsonNode b){fields(b,"expectedVersion","unitCount");return service.increaseResourceCapacity(a,tenantId,kind,resourceId,number(b,"expectedVersion"),integer(b,"unitCount"));}
    @PostMapping("/consumables") @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary="创建简化消耗型资源定义",description="仅ADMIN，同租户科室。初始数量和计量单位不可覆盖，不增通用库存平台；当前可用/已预留/已消耗待A流水计量，不能从initialQuantity推导余额。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=ConsumableInput.class))))
    @ApiResponse(responseCode="201",description="定义已创建")
    public Consumable create(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@RequestBody JsonNode b){fields(b,"id","departmentId","code","name","quantityUnit","initialQuantity");return service.createConsumable(a,tenantId,uuid(b,"id"),uuid(b,"departmentId"),text(b,"code"),text(b,"name"),text(b,"quantityUnit"),integer(b,"initialQuantity"));}
    @GetMapping("/consumables/{id}") @Operation(summary="读取精确消耗资源定义",description="仅ADMIN。同租户精确id读取，不返回虚构可用余额。")
    public Consumable consumable(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID id){return service.consumable(a,tenantId,id);}
    @GetMapping("/exam-items/{examId}/consumables") @Operation(summary="读取项目消耗需求草稿",description="仅ADMIN。空数组为无需消耗品，按真实id和整数单位计量；正式消费以已发布快照为准。")
    public ExamConsumables needs(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID examId){return service.examConsumables(a,tenantId,examId);}
    @PutMapping("/exam-items/{examId}/consumables")
    @Operation(summary="配置项目消耗需求",description="仅ADMIN完整替换、最多100种。同租户稳定consumableId，每种数量1至10亿，不能重复；项目共享version，不直接扣库存。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=NeedsInput.class))))
    public ExamConsumables needsPut(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable UUID examId,@RequestBody JsonNode b){
        fields(b,"expectedVersion","needs");var values=b.get("needs");if(!values.isArray() || values.size()>100)throw new IllegalArgumentException();
        var needs=new ArrayList<ConsumableNeed>();for(var v:values){fields(v,"consumableId","quantity");needs.add(new ConsumableNeed(uuid(v,"consumableId"),integer(v,"quantity")));}
        return service.replaceExamConsumables(a,tenantId,examId,number(b,"expectedVersion"),needs);
    }
    @GetMapping("/resources/{kind}/{resourceId}/daily-quotas/{date}") @Operation(summary="读取业务日配额定义",description="仅ADMIN。独立于物理容量；无配置404，明确零额度200。totalCapacity=generalCapacity+reservedCapacity，预留为总量中的独立通道。不返回可用余额，真实扣减/释放/授权转换待交易流水。")
    public QuotaDefinition quota(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable QuotaResourceKind kind,@PathVariable UUID resourceId,@PathVariable LocalDate date){return service.resourceQuota(a,tenantId,kind,resourceId,date);}
    @PutMapping("/resources/{kind}/{resourceId}/daily-quotas/{date}")
    @Operation(summary="配置业务日配额上限",description="仅ADMIN。首次expectedVersion=0，后续比较桶version。稳定bucket id及首次IANA时区/业务日不变，各通道只允许保持或增加；降低、互转或更换时区409，不能重置已使用计数。资源与消耗品同租户，数量单位为物理资源服务次数或消耗品整数单位。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=QuotaInput.class))))
    public QuotaDefinition quotaPut(@AuthenticationPrincipal Actor a,@PathVariable UUID tenantId,@PathVariable QuotaResourceKind kind,@PathVariable UUID resourceId,@PathVariable LocalDate date,@RequestBody JsonNode b){fields(b,"expectedVersion","zoneId","generalCapacity","reservedCapacity");return service.putResourceQuota(a,tenantId,kind,resourceId,date,text(b,"zoneId"),integer(b,"generalCapacity"),integer(b,"reservedCapacity"),number(b,"expectedVersion"));}
    @ExceptionHandler({IllegalArgumentException.class,DateTimeException.class}) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
