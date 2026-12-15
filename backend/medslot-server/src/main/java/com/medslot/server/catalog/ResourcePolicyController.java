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
@RequestMapping("/api/tenants/{tenantId}/exam-items/{id}/resource-policy")
public class ResourcePolicyController {
    private final IdentityService service;
    public ResourcePolicyController(IdentityService service){this.service=service;}
    @Schema(name="ExamResourceCombinationInput")
    public record CombinationInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID id,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) List<UUID> equipmentIds,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,description="staff_resource.id，不是工作人员档案或账号ID") List<UUID> staffResourceIds,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) List<UUID> roomIds){}
    @Schema(name="ExamResourceSubstitutionInput")
    public record SubstitutionInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID combinationId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,allowableValues={"EQUIPMENT","STAFF"}) String resourceKind,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID sourceId,@Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID targetId){}
    @Schema(name="ExamResourcePolicyReplace")
    public record Replace(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) @ArraySchema(maxItems=100,schema=@Schema(implementation=CombinationInput.class)) List<CombinationInput> combinations,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) @ArraySchema(maxItems=100,schema=@Schema(implementation=SubstitutionInput.class)) List<SubstitutionInput> substitutions){}
    @io.swagger.v3.oas.annotations.Operation(description="ADMIN读取当前配置；configured不表示当前时段可分配。执行时重验当前能力/资质/兼容与资源状态。")
    @GetMapping public ExamResourcePolicy read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID id){
        return service.resourcePolicy(actor,tenantId,id);
    }
    @io.swagger.v3.oas.annotations.Operation(description="ADMIN完整替换项目合法组合及显式单向替代。设备能力按独立单元匹配数量，人员须具项目资质，设备须有合格操作者及兼容房间。替代绑定具体组合，不反向/传递推断，不替代用户同意。项目共用版本，静态规则不满足或陈旧版本409，未知对象404，重复/自替代/非法字段400。双空数组清空策略，不恢复自由组合。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=Replace.class))))
    @PutMapping public ExamResourcePolicy replace(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID id,@RequestBody JsonNode body){
        var version=body.path("expectedVersion");var combinations=body.path("combinations");var substitutions=body.path("substitutions");
        if(body.size()!=3 || !version.isIntegralNumber() || !version.canConvertToLong() ||
            !combinations.isArray() || combinations.size()>100 || !substitutions.isArray() || substitutions.size()>100) throw new IllegalArgumentException();
        var groups=new ArrayList<ResourceCombination>();var alternatives=new ArrayList<ResourceSubstitution>();
        for(var c:combinations){
            if(c.size()!=4) throw new IllegalArgumentException();
            groups.add(new ResourceCombination(uuid(c,"id"),ids(c.path("equipmentIds")),ids(c.path("staffResourceIds")),ids(c.path("roomIds"))));
        }
        for(var s:substitutions){
            if(s.size()!=4 || !s.path("resourceKind").isTextual()) throw new IllegalArgumentException();
            alternatives.add(new ResourceSubstitution(uuid(s,"combinationId"),CalendarResourceKind.valueOf(s.get("resourceKind").textValue()),
                uuid(s,"sourceId"),uuid(s,"targetId")));
        }
        return service.replaceResourcePolicy(actor,tenantId,id,version.longValue(),groups,alternatives);
    }
    private static UUID uuid(JsonNode value,String field){
        if(!value.path(field).isTextual()) throw new IllegalArgumentException();
        return UUID.fromString(value.get(field).textValue());
    }
    private static List<UUID> ids(JsonNode values){
        if(!values.isArray() || values.size()>100) throw new IllegalArgumentException();
        var result=new ArrayList<UUID>();
        for(var value:values){
            if(!value.isTextual()) throw new IllegalArgumentException();
            result.add(UUID.fromString(value.textValue()));
        }
        return result;
    }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
