package com.medslot.server.catalog;
import io.swagger.v3.oas.models.media.Schema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

@Configuration @Profile("identity & dev-openapi & !prod")
public class SafetyOpenApiDocumentation {
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    OpenApiCustomizer resourceSafetyDocumentation(){
        return api->{
            var schemas=api.getComponents().getSchemas();
            for(var name:java.util.List.of("ResourceStatusReplace","ResourceMaintenanceReplace","ResourceMaintenanceWindowInput")){
                var schema=schemas.get(name);
                if(schema!=null) schema.setAdditionalProperties(false);
            }
            var maintenance=schemas.get("ResourceMaintenanceReplace");
            if(maintenance!=null) ((Schema<?>)maintenance.getProperties().get("windows")).setMaxItems(100);
            var response=schemas.get("ResourceSafety");
            if(response!=null){
                ((Schema<?>)response.getProperties().get("status")).setDescription("人工运营状态，不替代人员active、维护窗口、开放休息或预约占用校验。恢复必须经过RECOVERY_PENDING及授权确认。");
                ((Schema<?>)response.getProperties().get("version")).setDescription("设备/房间/人员资源共享版本，日历/资料/资质修改也会使旧版本失效。");
            }
            for(var name:java.util.List.of("ResourceMaintenance","ResourceMaintenanceWindowInput")){
                var window=schemas.get(name);
                if(window!=null) ((Schema<?>)window.getProperties().get("id")).setDescription("客户端提供的稳定维护窗口UUID，在当前租户及资源内唯一；不是资源ID。");
            }
        };
    }
}
