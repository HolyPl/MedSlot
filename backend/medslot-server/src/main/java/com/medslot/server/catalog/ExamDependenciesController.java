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
@RequestMapping("/api/tenants/{tenantId}/exam-items/{id}/dependencies")
public class ExamDependenciesController {
    private final IdentityService service;
    public ExamDependenciesController(IdentityService service){this.service=service;}
    @Schema(name="ExamDependencyInput")
    public record Input(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID prerequisiteExamItemId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",maximum="2147483647",
            description="前置检查服务结束到本检查服务开始的最小整数秒") int minGapSeconds){}
    @Schema(name="ExamDependenciesReplace")
    public record Replace(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="完整前置集合，空数组清空")
        @ArraySchema(maxItems=100,schema=@Schema(implementation=Input.class)) List<Input> prerequisites){}
    @GetMapping public ExamDependencies read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID id){
        return service.examDependencies(actor,tenantId,id);
    }
    @io.swagger.v3.oas.annotations.Operation(description="ADMIN配置前置检查及最小间隔。项目共享版本；成环或陈旧版本409，未知前置404，非法/自依赖/重复400。空集合清空，不创建或删除检查任务。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,
        content=@Content(schema=@Schema(implementation=Replace.class))))
    @PutMapping public ExamDependencies replace(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody JsonNode body){
        var version=body.path("expectedVersion");var values=body.path("prerequisites");
        if(body.size()!=2 || !version.isIntegralNumber() || !version.canConvertToLong() ||
            !values.isArray() || values.size()>100) throw new IllegalArgumentException();
        var edges=new ArrayList<ExamPrerequisite>();
        for(var value:values){
            var gap=value.path("minGapSeconds");
            if(value.size()!=2 || !value.path("prerequisiteExamItemId").isTextual() ||
                !gap.isIntegralNumber() || !gap.canConvertToInt()) throw new IllegalArgumentException();
            edges.add(new ExamPrerequisite(UUID.fromString(value.get("prerequisiteExamItemId").textValue()),gap.intValue()));
        }
        return service.replaceExamDependencies(actor,tenantId,id,version.longValue(),edges);
    }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
