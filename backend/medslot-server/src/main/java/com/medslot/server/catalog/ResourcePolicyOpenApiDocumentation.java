package com.medslot.server.catalog;
import io.swagger.v3.oas.models.media.Schema;
import java.util.*;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

@Configuration @Profile("identity & dev-openapi & !prod")
public class ResourcePolicyOpenApiDocumentation {
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    @SuppressWarnings({"rawtypes","unchecked"})
    OpenApiCustomizer examResourcePolicyDocumentation(){
        return api->{
            var schemas=api.getComponents().getSchemas();
            for(var name:List.of("ExamResourcePolicyReplace","ExamResourceCombinationInput","ExamResourceSubstitutionInput")){
                var schema=schemas.get(name);
                if(schema!=null) schema.setAdditionalProperties(false);
            }
            var replace=schemas.get("ExamResourcePolicyReplace");
            if(replace!=null) for(var name:List.of("combinations","substitutions"))
                ((Schema<?>)replace.getProperties().get(name)).setMaxItems(100);
            var input=schemas.get("ExamResourceCombinationInput");
            if(input!=null){
                input.setDescription("每类ID不重复，三类合计最多100个独立资源单元；数量必须与项目需求精确匹配。");
                for(var name:List.of("equipmentIds","staffResourceIds","roomIds")){
                    var value=(Schema<?>)input.getProperties().get(name);
                    value.setMaxItems(100);value.setUniqueItems(true);
                }
            }
            var substitution=schemas.get("ResourceSubstitution");
            if(substitution!=null) ((Schema)substitution.getProperties().get("resourceKind")).setEnum(List.of("EQUIPMENT","STAFF"));
            var policy=schemas.get("ExamResourcePolicy");
            if(policy!=null){
                ((Schema<?>)policy.getProperties().get("version")).setDescription("项目共享exam_item版本，目录/需求/时长/偏移/依赖修改均使旧策略版本失效。");
                ((Schema<?>)policy.getProperties().get("configured")).setDescription("表示是否保存过显式策略；false或组合空集均不能自由分配，不证明当前仍合法或时段可用。");
                ((Schema<?>)policy.getProperties().get("substitutions")).setDescription("绑定具体组合的显式单向设备/人员替代。机构许可不是用户同意，不反向/传递推断；组合执行时重验完整约束。");
            }
        };
    }
}
