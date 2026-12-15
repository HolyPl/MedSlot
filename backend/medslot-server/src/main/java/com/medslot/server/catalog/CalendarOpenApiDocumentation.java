package com.medslot.server.catalog;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import io.swagger.v3.oas.models.media.Schema;

@Configuration @Profile("identity & dev-openapi & !prod")
public class CalendarOpenApiDocumentation {
    @Bean @Order(Ordered.LOWEST_PRECEDENCE)
    OpenApiCustomizer resourceCalendarDocumentation(){
        return api->{
            var input=api.getComponents().getSchemas().get("ResourceCalendarReplace");
            if(input!=null){
                input.setAdditionalProperties(false);
                ((Schema<?>)input.getProperties().get("openWindows")).setMaxItems(100);
                ((Schema<?>)input.getProperties().get("breaks")).setMaxItems(100);
            }
            var window=api.getComponents().getSchemas().get("ResourceCalendarWindowInput");
            if(window!=null) window.setAdditionalProperties(false);
            var schema=api.getComponents().getSchemas().get("ResourceCalendar");
            if(schema==null) return;
            ((Schema<?>)schema.getProperties().get("zoneId")).nullable(true)
                .description("首次配置确定资源日历时区；同资源后续日期不可静默更换。未配置日期为null。");
            ((Schema<?>)schema.getProperties().get("configured")).description("false为未配置，不能据此视为全天开放；true且空开放区间表示明确关闭。");
            ((Schema<?>)schema.getProperties().get("version")).description("设备/房间/人员资源共享版本；其他日期或资料修改会使旧版本失效。");
            ((Schema<?>)schema.getProperties().get("workingWindows")).description("仅开放减休息的几何结果，不包含运营状态、人员active、维护或预约占用，不是最终可分配性。");
        };
    }
}
