package com.medslot.server.catalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import io.swagger.v3.oas.annotations.media.*;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/resources/{kind}/{id}")
public class ResourceSafetyController {
    private final IdentityService service;
    public ResourceSafetyController(IdentityService service){this.service=service;}
    @Schema(name="ResourceStatusReplace")
    public record StatusInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) ResourceOperatingStatus status){}
    @Schema(name="ResourceMaintenanceWindowInput")
    public record MaintenanceInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED) UUID id,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,format="date-time") String start,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,format="date-time") String end,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,minLength=1,maxLength=500) String reason){}
    @Schema(name="ResourceMaintenanceReplace")
    public record MaintenanceReplace(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) @ArraySchema(maxItems=100,schema=@Schema(implementation=MaintenanceInput.class))
        List<MaintenanceInput> windows){}
    @GetMapping("/safety")
    public ResourceSafety read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable CalendarResourceKind kind,@PathVariable UUID id){
        return service.resourceSafety(actor,tenantId,kind,id);
    }
    @io.swagger.v3.oas.annotations.Operation(description="ADMIN确认运营状态，资源共享版本。不可用/维护须先到RECOVERY_PENDING，再经授权确认到AVAILABLE。人员active及维护窗口独立，AVAILABLE不单独构成可分配结论。尚无正式预约/事故消费者。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=StatusInput.class))))
    @PutMapping("/operating-status")
    public ResourceSafety status(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable CalendarResourceKind kind,@PathVariable UUID id,@RequestBody JsonNode body){
        if(body.size()!=2 || !body.path("status").isTextual()) throw new IllegalArgumentException();
        return service.setResourceOperatingStatus(actor,tenantId,kind,id,version(body),ResourceOperatingStatus.valueOf(body.get("status").textValue()));
    }
    @io.swagger.v3.oas.annotations.Operation(description="ADMIN整组替换维护窗口，空数组清空；半开区间不重叠，微秒精度。成功推进资源共享版本。正式预约影响处理待A预约/事故接口接入，不自动取消承诺。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,content=@Content(schema=@Schema(implementation=MaintenanceReplace.class))))
    @PutMapping("/maintenance")
    public ResourceSafety maintenance(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,@PathVariable CalendarResourceKind kind,@PathVariable UUID id,@RequestBody JsonNode body){
        var windows=body.path("windows");
        if(body.size()!=2 || !windows.isArray() || windows.size()>100) throw new IllegalArgumentException();
        var values=new ArrayList<ResourceMaintenance>();
        for(var w:windows){
            if(w.size()!=4 || !w.path("id").isTextual() || !w.path("start").isTextual() || !w.path("end").isTextual() || !w.path("reason").isTextual())
                throw new IllegalArgumentException();
            values.add(new ResourceMaintenance(UUID.fromString(w.get("id").textValue()),Instant.parse(w.get("start").textValue()),
                Instant.parse(w.get("end").textValue()),w.get("reason").textValue()));
        }
        return service.replaceResourceMaintenance(actor,tenantId,kind,id,version(body),values);
    }
    private static long version(JsonNode body){
        var v=body.path("expectedVersion");
        if(!v.isIntegralNumber() || !v.canConvertToLong()) throw new IllegalArgumentException();
        return v.longValue();
    }
    @ExceptionHandler({IllegalArgumentException.class,DateTimeException.class}) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
