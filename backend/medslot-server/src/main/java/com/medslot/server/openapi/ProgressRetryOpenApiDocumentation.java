package com.medslot.server.openapi;

import io.swagger.v3.oas.models.media.*;
import io.swagger.v3.oas.models.parameters.*;
import io.swagger.v3.oas.models.responses.ApiResponse;
import java.math.BigDecimal;
import java.util.*;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

@Configuration @Profile("identity & dev-openapi & !prod")
public class ProgressRetryOpenApiDocumentation {
    @Bean @Order(Ordered.LOWEST_PRECEDENCE-1) OpenApiCustomizer progressRetryContracts() {
        return api->{
            var schemas=api.getComponents().getSchemas();
            schemas.put("ProgressRetryError",new ObjectSchema().addProperty("code",new StringSchema().pattern("^[A-Z_]+$"))
                .addProperty("message",new StringSchema()).required(List.of("code","message")));
            schemas.put("NotificationRetryRequest",new ObjectSchema().addProperty("expectedFence",new StringSchema().pattern("0|[1-9][0-9]{0,18}").description("精确int64十进制字符串，不接受JSON数值"))
                .required(List.of("expectedFence")).additionalProperties(false));
            var phases=List.of("SOLVING","VERIFYING","PLANS_READY","NO_MATCH","UNKNOWN","FAILED","INTERRUPTED","QUEUED","RUNNING","READY","PARTIAL","MANUAL_REQUIRED","STALE","SUPERSEDED");
            schemas.put("SolveProgressSnapshot",new ObjectSchema().addProperty("kind",new StringSchema()._enum(List.of("BOOKING","RECOVERY")))
                .addProperty("streamId",new StringSchema().format("uuid")).addProperty("headSeq",new StringSchema().pattern("[1-9][0-9]{0,18}"))
                .addProperty("state",new StringSchema()._enum(phases)).addProperty("terminal",new BooleanSchema())
                .addProperty("code",new StringSchema()._enum(List.of("STATE_COMMITTED","REQUERY_REQUIRED")))
                .required(List.of("kind","streamId","headSeq","state","terminal","code")).additionalProperties(false));
            schemas.put("SolveProgressEvent",new ObjectSchema().addProperty("seq",new StringSchema().pattern("[1-9][0-9]{0,18}"))
                .addProperty("phase",new StringSchema()._enum(phases)).addProperty("code",new StringSchema()._enum(List.of("STATE_COMMITTED","TAKEOVER","BASELINE","REQUERY_REQUIRED")))
                .addProperty("occurredAt",new StringSchema().format("date-time")).required(List.of("seq","phase","code","occurredAt")).additionalProperties(false));
            for(String path:List.of("/api/tenants/{tenantId}/exam-orders/{orderId}/plan-progress/{progressId}/events",
                "/api/tenants/{tenantId}/incidents/{incidentId}/recovery-plans/{jobId}/events",
                "/api/tenants/{tenantId}/notification-jobs","/api/tenants/{tenantId}/notification-jobs/{jobRef}/retry")) {
                var item=api.getPaths().get(path);if(item==null)continue;
                for(var op:item.readOperations()) {
                    boolean stream=path.endsWith("/events"),retry=path.endsWith("/retry");
                    op.getResponses().remove("500");
                    for(String code:List.of("400","404","409","503"))op.getResponses().addApiResponse(code,new ApiResponse().description(switch(code){case "400"->"严格参数或游标格式非法";case "404"->"对象不在本人/事故范围或尚未登记";case "409"->"未来游标、陈旧栅栏、异体命令或来源不再有效";default->"权威数据暂不可用";})
                        .content(new Content().addMediaType("application/json",new MediaType().schema(new Schema<>().$ref("#/components/schemas/ProgressRetryError")))));
                    if(op.getParameters()!=null)for(var p:op.getParameters()) {
                        if("limit".equals(p.getName()))p.getSchema().minimum(BigDecimal.ONE).maximum(BigDecimal.valueOf(50));
                        if("cursor".equals(p.getName()))p.getSchema().maxLength(512);
                        if("state".equals(p.getName()))p.getSchema().setEnum(List.of("READY","RUNNING","RETRY","DONE","SUPPRESSED","DEAD"));
                    }
                    if(stream) {
                        op.addExtension("x-sse-data-schemas",Map.of("snapshot",Map.of("$ref","#/components/schemas/SolveProgressSnapshot"),"reset",Map.of("$ref","#/components/schemas/SolveProgressSnapshot"),"progress",Map.of("$ref","#/components/schemas/SolveProgressEvent")));
                        op.getResponses().get("200").setContent(new Content().addMediaType("text/event-stream",new MediaType().schema(new StringSchema().description("event snapshot/reset/progress；id=kind/streamUUID/seq；headSeq/seq均十进制字符串。仅有限状态码，无患者、候选或审批详情。心跳无id，重放每页最多64，累计落后>512或缺口时reset。"))));
                        op.getResponses().addApiResponse("204",new ApiResponse().description("终态且游标追平，无响应体"));
                        op.getResponses().addApiResponse("429",new ApiResponse().description("本人2条或实例32条有界连接已满"));
                    }
                    if(retry) {
                        op.setRequestBody(new RequestBody().required(true).content(new Content().addMediaType("application/json",new MediaType().schema(new Schema<>().$ref("#/components/schemas/NotificationRetryRequest")))));
                        if(op.getParameters()==null)op.setParameters(new ArrayList<>());
                        if(op.getParameters().stream().noneMatch(p->"Idempotency-Key".equals(p.getName())))op.addParametersItem(new HeaderParameter().name("Idempotency-Key").required(true).schema(new StringSchema().format("uuid")));
                        for(var parameter:op.getParameters())if("Idempotency-Key".equals(parameter.getName())){parameter.setRequired(true);parameter.setSchema(new StringSchema().format("uuid"));}
                        for(String success:List.of("200","202"))op.getResponses().addApiResponse(success,new ApiResponse().description(success.equals("202")?"首次合法重排":"同键同体原回执")
                            .content(new Content().addMediaType("application/json",new MediaType().schema(new Schema<>().$ref("#/components/schemas/NotificationRetryReceipt")))));
                    }
                }
            }
        };
    }
}
