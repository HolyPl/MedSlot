package com.medslot.server.observation;

import io.swagger.v3.oas.models.media.*;
import io.swagger.v3.oas.models.responses.ApiResponse;
import java.math.BigDecimal;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/** Keep these read-only query contracts independent of legacy global defaults. */
@Configuration @Profile("identity & dev-openapi & !prod")
public class ObservationOpenApiDocumentation {
 @Bean @Order(Ordered.LOWEST_PRECEDENCE) OpenApiCustomizer observationContracts(){return api->{
  api.getComponents().addSchemas("TenantOperationError",new ObjectSchema()
   .addProperty("code",new StringSchema()._enum(List.of("INVALID_QUERY","FORBIDDEN","SOURCE_UNAVAILABLE","DB_POOL_OVERLOADED")))
   .addProperty("reason",new StringSchema().description("仅认证阶段DB许可耗尽时返回DB_POOL_OVERLOADED"))
   .required(List.of("code")));
  for(String suffix:List.of("summary","events")){
   var item=api.getPaths().get("/api/tenants/{tenantId}/operations/"+suffix);if(item==null)continue;
   var op=item.getGet();var responses=op.getResponses();
   for(String code:List.of("404","429","500"))responses.remove(code);
   for(String code:List.of("400","503"))responses.addApiResponse(code,new ApiResponse()
    .description(code.equals("400")?"INVALID_QUERY：参数、枚举、时间窗口或绑定游标非法":"SOURCE_UNAVAILABLE：权威数据暂不可读；认证连接许可耗尽时DB_POOL_OVERLOADED。不会返回伪造空摘要。")
    .content(new Content().addMediaType("application/json",new MediaType().schema(new Schema<>().$ref("#/components/schemas/TenantOperationError")))));
   if(op.getParameters()!=null)for(var p:op.getParameters()){
    if("limit".equals(p.getName()))p.getSchema().minimum(BigDecimal.ONE).maximum(BigDecimal.valueOf(50));
    // springdoc may reuse a String schema across parameters; do not mutate that shared instance.
    if("cursor".equals(p.getName()))p.setSchema(new StringSchema().maxLength(2048));
   }
  }
 };}
}
