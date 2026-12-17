package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import io.swagger.v3.oas.annotations.media.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/exam-items/{id}/occupation-offsets")
public class ExamOccupationOffsetsController {
    private final IdentityService service;
    public ExamOccupationOffsetsController(IdentityService service){this.service=service;}
    public record OffsetInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) OccupationResourceKind resourceKind,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",maximum="2147483647") int beforeSeconds,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",maximum="2147483647",description="不可压缩的必要清理/保护尾段，不能被挪作缓冲") int afterSeconds,
        @Schema(requiredMode=Schema.RequiredMode.NOT_REQUIRED,minimum="0",maximum="2147483647",description="可选独立固定缓冲（默认0），仅计入计划占用[s-p,s+d+c+b)，不影响实际清理尾段c") Integer bufferSeconds){}
    public record Replace(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="四类各一条；0为显式不延长服务区间")
        @ArraySchema(minItems=4,maxItems=4,schema=@Schema(implementation=OffsetInput.class)) List<OffsetInput> offsets){}
    @GetMapping public ExamOccupationOffsets read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID id){
        return service.examOccupationOffsets(actor,tenantId,id);
    }
    @io.swagger.v3.oas.annotations.Operation(requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,
        content=@Content(schema=@Schema(implementation=Replace.class))))
    @PutMapping public ExamOccupationOffsets replace(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
            @PathVariable UUID id,@RequestBody JsonNode body){
        var version=body.path("expectedVersion");var values=body.path("offsets");
        if(body.size()!=2 || !version.isIntegralNumber() || !version.canConvertToLong() || !values.isArray() || values.size()!=4)
            throw new IllegalArgumentException();
        var offsets=new ArrayList<OccupationOffset>();
        for(var value:values){
            boolean hasBuf = value.has("bufferSeconds");
            int expectedFields = hasBuf ? 4 : 3;
            if(value.size()!=expectedFields || !value.path("resourceKind").isTextual()) throw new IllegalArgumentException();
            int buf = hasBuf ? seconds(value.path("bufferSeconds")) : 0;
            offsets.add(new OccupationOffset(OccupationResourceKind.valueOf(value.get("resourceKind").textValue()),
                seconds(value.path("beforeSeconds")),seconds(value.path("afterSeconds")),buf));
        }
        return service.replaceExamOccupationOffsets(actor,tenantId,id,version.longValue(),offsets);
    }
    private static int seconds(JsonNode value){
        if(!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException();
        return value.intValue();
    }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
