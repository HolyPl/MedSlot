package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/exam-items/{id}/resource-requirements")
public class ExamResourceRequirementsController {
    private final IdentityService service;
    public ExamResourceRequirementsController(IdentityService service){this.service=service;}
    public record EquipmentInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,pattern="^[a-z][a-z0-9-]{1,31}$") String capabilityCode,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",maximum="100") int quantity){}
    public record StaffInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) StaffResourceKind kind,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1",maximum="100") int quantity){}
    public record Replace(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="0",maximum="100") int roomQuantity,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) List<EquipmentInput> equipment,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) List<StaffInput> staff){}
    @GetMapping public ExamResourceRequirements read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable UUID id){
        return service.examResourceRequirements(actor,tenantId,id);
    }
    @io.swagger.v3.oas.annotations.Operation(requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,
        content=@io.swagger.v3.oas.annotations.media.Content(schema=@Schema(implementation=Replace.class))))
    @PutMapping public ExamResourceRequirements replace(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
            @PathVariable UUID id,@RequestBody JsonNode body){
        var version=body.path("expectedVersion");var rooms=body.path("roomQuantity");
        if(body.size()!=4 || !version.isIntegralNumber() || !version.canConvertToLong() ||
            !rooms.isIntegralNumber() || !rooms.canConvertToInt() ||
            !body.path("equipment").isArray() || !body.path("staff").isArray()) throw new IllegalArgumentException();
        if(body.get("equipment").size()>100 || body.get("staff").size()>2) throw new IllegalArgumentException();
        var equipment=new ArrayList<EquipmentNeed>();var staff=new ArrayList<StaffNeed>();
        for(var need:body.get("equipment")){
            if(need.size()!=2 || !need.path("capabilityCode").isTextual()) throw new IllegalArgumentException();
            equipment.add(new EquipmentNeed(need.get("capabilityCode").textValue(),quantity(need)));
        }
        for(var need:body.get("staff")){
            if(need.size()!=2 || !need.path("kind").isTextual()) throw new IllegalArgumentException();
            staff.add(new StaffNeed(StaffResourceKind.valueOf(need.get("kind").textValue()),quantity(need)));
        }
        return service.replaceExamResourceRequirements(actor,tenantId,id,version.longValue(),rooms.intValue(),equipment,staff);
    }
    private static int quantity(JsonNode need){
        var q=need.path("quantity");
        if(!q.isIntegralNumber() || !q.canConvertToInt()) throw new IllegalArgumentException();
        return q.intValue();
    }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
