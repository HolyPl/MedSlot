package com.medslot.server.overload;
import io.swagger.v3.oas.models.media.*;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.headers.Header;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import java.util.*;
@Configuration @Profile("identity")
public class OverloadOpenApiDocumentation {
 @Bean @org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE) OpenApiCustomizer overloadDocumentation(){return api->{
  var schema=new ObjectSchema().addProperty("code",new StringSchema()).addProperty("reason",new StringSchema()).addProperty("message",new StringSchema());
  api.getComponents().addSchemas("OverloadAdmissionError",schema);
  Set<String> suffixes=Set.of("/resource-search","/plans","/change-plans","/recovery-plans","/agent-runs","/turns","/events");
  api.getPaths().forEach((path,item)->item.readOperationsMap().forEach((method,op)->{
   boolean high=!path.contains("/operations/")&&suffixes.stream().anyMatch(path::endsWith);
   if(high){
    var old503=op.getResponses().get("503");
    Schema<?> original503=old503!=null&&old503.getContent()!=null&&old503.getContent().get("application/json")!=null ? old503.getContent().get("application/json").getSchema():null;
    Schema<?> error503=new Schema<>().$ref("#/components/schemas/OverloadAdmissionError");
    if(original503!=null)error503=new ComposedSchema().anyOf(List.of(error503,original503));
    op.getResponses().addApiResponse("429",new ApiResponse().description("RATE_LIMITED；用户操作与机构共享双桶原子准入；不改变业务事实。Redis不可用时本实例保守有界降级。SSE仅按开连接计费。")
     .addHeaderObject("Retry-After",new Header().schema(new StringSchema()).description("至少1秒"))
     .content(new Content().addMediaType("application/json",new MediaType().schema(new Schema<>().$ref("#/components/schemas/OverloadAdmissionError")))));
    op.getResponses().addApiResponse("503",new ApiResponse().description("COMPUTE_BUSY / ADMISSION_CAPACITY / DB_POOL_OVERLOADED 或原服务不可用；有界拒绝，已接收预约进度按FAILED收口，不表示无解。")
     .addHeaderObject("Retry-After",new Header().schema(new StringSchema())).content(new Content().addMediaType("application/json",new MediaType().schema(error503))));
   }
   if(path.endsWith("/holds")&&method==io.swagger.v3.oas.models.PathItem.HttpMethod.POST)
    op.getResponses().addApiResponse("429",new ApiResponse().description("HOLD_COOLDOWN：本人15分钟内3次BOOKING/AGENT预占自然到期未确认；含retryAt、OFFLINE_SERVICE_DESK；同键历史成功先重放，候补邀请不计冷却。")
     .addHeaderObject("Retry-After",new Header().schema(new StringSchema()))
     .content(new Content().addMediaType("application/json",new MediaType().schema(new Schema<>().$ref("#/components/schemas/BookingErrorResponse")))));
  }));
 };}
}
