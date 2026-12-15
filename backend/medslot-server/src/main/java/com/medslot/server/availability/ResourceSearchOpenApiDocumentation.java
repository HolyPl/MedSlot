package com.medslot.server.availability;

import io.swagger.v3.oas.models.media.Schema;
import java.util.*;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

@Configuration @Profile("identity & dev-openapi & !prod")
public class ResourceSearchOpenApiDocumentation {
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    @SuppressWarnings({"rawtypes","unchecked"})
    OpenApiCustomizer resourceSearchDocumentation() {
        return api -> {
            if (api.getPaths() != null) {
                var item = api.getPaths().get("/api/tenants/{tenantId}/resource-search");
                if (item != null && item.getPost() != null) {
                    item.getPost().setTags(List.of("资源检索诊断"));
                    item.getPost().setSecurity(List.of(new io.swagger.v3.oas.models.security.SecurityRequirement().addList("bearerAuth")));
                }
            }
            var schemas = api.getComponents().getSchemas();
            if (schemas == null) return;
            for (var name : List.of("ResourceSearchInput", "ResourceSearchItemInput", "ResourceSearchSubstitutionInput")) {
                var schema = schemas.get(name);
                if (schema == null) continue;
                schema.setAdditionalProperties(false);
                if (name.equals("ResourceSearchInput")) {
                    schema.setRequired(new ArrayList<>(List.of("orderId", "expectedRevision", "items", "windowStart", "windowEnd")));
                    var items = (Schema) schema.getProperties().get("items");
                    items.setMinItems(1); items.setMaxItems(20);
                    var subs = (Schema) schema.getProperties().get("allowedSubstitutions");
                    subs.setMaxItems(100); subs.setUniqueItems(true);
                    ((Schema) schema.getProperties().get("windowStart")).setDescription("患者可到场绝对UTC窗口起点，微秒精度；半开窗口与服务/患者完整占用均包含在内");
                } else {
                    schema.setRequired(new ArrayList<>(schema.getProperties().keySet()));
                    if (name.equals("ResourceSearchSubstitutionInput")) {
                        ((Schema) schema.getProperties().get("resourceKind")).setEnum(List.of("EQUIPMENT", "STAFF"));
                    } else {
                        schema.setRequired(new ArrayList<>(List.of("itemId", "ruleRef", "ruleDigest")));
                        var digest = (Schema) schema.getProperties().get("ruleDigest");
                        digest.setPattern("^[0-9a-f]{64}$");
                        for (var key : List.of("equipmentIds", "staffResourceIds")) {
                            var prop = (Schema) schema.getProperties().get(key);
                            prop.setMaxItems(100); prop.setUniqueItems(true); prop.setNullable(true);
                        }
                    }
                }
            }
            var result = schemas.get("ResourceSearchResult");
            if (result != null) {
                result.setAdditionalProperties(false);
                result.setRequired(new ArrayList<>(result.getProperties().keySet()));
                var props = result.getProperties();
                ((Schema) props.get("coverage")).setDescription("固定CONFIGURATION_ONLY；不是AUTHORITY_COMPLETE");
                ((Schema) props.get("status")).setDescription("阶段I始终UNKNOWN；200含UNKNOWN是只读诊断完成，不是预约成功");
                ((Schema) props.get("configurationOutcome")).setDescription("NONEMPTY/EMPTY/INCOMPLETE，仅判断本次配置域；不得解释为全业务无解或可预约");
                ((Schema) props.get("configurationCandidates")).setDescription("按item、原组合ID、显式定向替代集合、父资源与稳定unit映射列出的配置起点闭区间；不是availableSlots/Plan/Hold");
                ((Schema) props.get("completeWithinRequest")).setDescription("是否完整枚举本次配置域并与权威事实覆盖独立；预算或缺失配置时为false");
                ((Schema) props.get("sourceCoverage")).setDescription("CONFIGURATION/ALLOCATIONS/PATIENT_BLOCKS/ACTUAL_USAGE/STOCK_BALANCE/QUOTA_BALANCE分别READY/MISSING/UNSUPPORTED并附范围；缺源不得当空闲");
                ((Schema) props.get("reasons")).setDescription("始终含AUTHORITY_SOURCE_NOT_READY，并可含MISSING_POLICY/MISSING_QUOTA_DEFINITION/BUDGET_EXHAUSTED等");
                ((Schema) props.get("limitations")).setDescription("预算限制维度/已检查规模、缺失配置与版本缺口，不得静默裁剪");
            }
            for (var entry : schemas.entrySet()) {
                if (!entry.getKey().startsWith("ResourceSearch")) continue;
                var schema = entry.getValue();
                if (schema.getProperties() != null) schema.setAdditionalProperties(false);
            }
            var domain = schemas.get("ResourceSearchStartDomain");
            if (domain != null) {
                ((Schema) domain.getProperties().get("earliest")).setDescription("服务起点闭区间下界，包含");
                ((Schema) domain.getProperties().get("latest")).setDescription("服务起点闭区间上界，包含；earliest==latest为合法单点");
            }
        };
    }
}
