package com.medslot.server.catalog;

import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource/qualifications")
public class StaffQualificationsController {
    private final IdentityService service;
    public StaffQualificationsController(IdentityService service){this.service=service;}
    public record Replace(
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",description="人员资源版本，成功后加一",example="1") Long expectedVersion,
        @io.swagger.v3.oas.annotations.media.ArraySchema(maxItems=100,uniqueItems=true,schema=@Schema(type="string",format="uuid"),arraySchema=@Schema(description="必填，可执行检查项目ID；空集清空")) List<UUID> examItemIds,
        @io.swagger.v3.oas.annotations.media.ArraySchema(maxItems=100,uniqueItems=true,schema=@Schema(type="string",format="uuid"),arraySchema=@Schema(description="必填，可操作设备ID；空集清空")) List<UUID> equipmentIds) {}
    @GetMapping public StaffQualifications read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
            @PathVariable UUID departmentId,@PathVariable UUID staffId){
        return service.staffQualifications(actor,tenantId,departmentId,staffId);
    }
    @io.swagger.v3.oas.annotations.Operation(requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(
        required=true,content=@io.swagger.v3.oas.annotations.media.Content(
            schema=@Schema(implementation=Replace.class))))
    @PutMapping public StaffQualifications replace(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
            @PathVariable UUID departmentId,@PathVariable UUID staffId,@RequestBody JsonNode body){
        var version=body.path("expectedVersion");
        if(body.size()!=3 || !version.isIntegralNumber() || !version.canConvertToLong()) throw new IllegalArgumentException();
        return service.replaceStaffQualifications(actor,tenantId,departmentId,staffId,
            version.longValue(),ids(body.path("examItemIds")),ids(body.path("equipmentIds")));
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
