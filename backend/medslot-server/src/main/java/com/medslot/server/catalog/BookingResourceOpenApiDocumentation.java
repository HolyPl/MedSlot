package com.medslot.server.catalog;

import io.swagger.v3.oas.models.media.Schema;
import java.util.*;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

@Configuration @Profile("identity & dev-openapi & !prod")
public class BookingResourceOpenApiDocumentation {
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    @SuppressWarnings({"rawtypes","unchecked"})
    OpenApiCustomizer bookingResourceDocumentation(){return api->{
        var schemas=api.getComponents().getSchemas();
        for(var name:List.of("ExamBookingPolicyReplace","BookingRules","ResourceCapacityIncrease","ConsumableDefinitionCreate","ExamConsumablesReplace","ConsumableNeed","ResourceQuotaDefinitionPut")){
            var s=schemas.get(name);s.setAdditionalProperties(false);s.setRequired(new ArrayList<>(s.getProperties().keySet()));
        }
        var rules=schemas.get("BookingRules");rules.setDescription("机构显式配置，无默认阈值。日期首尾包含，使用IANA时区解析服务开始日期；提前期/截止均为整数秒，以锁内数据库时钟比较，精确边界允许。候补顺序仅为显式规则事实，不代表匹配/邀请算法已接入。");
        ((Schema)rules.getProperties().get("zoneId")).setDescription("IANA ZoneId，不接受固定偏移字符串");
        for(var key:List.of("minLeadSeconds","maxLeadSeconds","cancellationNoticeSeconds","rescheduleNoticeSeconds","waitlistNoticeSeconds","invitationTtlSeconds")){
            var s=(Schema)rules.getProperties().get(key);s.setMinimum(java.math.BigDecimal.valueOf(key.equals("invitationTtlSeconds")?1:0));s.setMaximum(java.math.BigDecimal.valueOf(Integer.MAX_VALUE));
        }
        ((Schema)rules.getProperties().get("firstDate")).setDescription("允许服务开始的首日，包含");
        ((Schema)rules.getProperties().get("lastDate")).setDescription("允许服务开始的末日，包含；不得早于首日");
        // OpenAPI 3.0 drops siblings of a pure $ref; wrap it so configured=false/null is actually represented.
        schemas.get("BookingPolicy").addProperty("rules",new io.swagger.v3.oas.models.media.ComposedSchema().type("object").nullable(true)
            .allOf(List.of(new Schema().$ref("#/components/schemas/BookingRules"))));
        ((Schema)schemas.get("BookingPolicy").getProperties().get("configured")).setDescription("false时rules=null，不可用于正式预约；草稿变化不影响已发布内容。");
        ((Schema)schemas.get("ExamConsumablesReplace").getProperties().get("needs")).setMaxItems(100);
        for(var key:List.of("ConsumableNeed"))((Schema)schemas.get(key).getProperties().get("quantity")).minimum(java.math.BigDecimal.ONE).maximum(java.math.BigDecimal.valueOf(1000000000));
        ((Schema)schemas.get("ResourceCapacity").getProperties().get("version")).setDescription("父物理资源共享版本，日历/运营/维护/容量变化都会影响该版本；不是占用计数。");
        ((Schema)schemas.get("QuotaDefinition").getProperties().get("totalCapacity")).setDescription("普通+预留两个不重叠通道之和，预留是总量的一部分；不是当前可用余额，配置不执行转换。");
        ((Schema)schemas.get("Consumable").getProperties().get("initialQuantity")).setDescription("不可覆盖的初始数量定义。当前可用量必须结合A的预留/实际消耗流水校验，不能用此字段假装余额。");
    };}
}
