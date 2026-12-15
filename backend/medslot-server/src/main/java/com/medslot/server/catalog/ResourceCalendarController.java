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
@RequestMapping("/api/tenants/{tenantId}/resources/{kind}/{id}/calendar/{date}")
public class ResourceCalendarController {
    private final IdentityService service;
    public ResourceCalendarController(IdentityService service){this.service=service;}
    @Schema(name="ResourceCalendarWindowInput")
    public record WindowInput(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,format="date-time") String start,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,format="date-time") String end){}
    @Schema(name="ResourceCalendarReplace")
    public record Replace(@Schema(requiredMode=Schema.RequiredMode.REQUIRED,minimum="1") long expectedVersion,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED,example="Asia/Shanghai") String zoneId,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) @ArraySchema(maxItems=100,schema=@Schema(implementation=WindowInput.class)) List<WindowInput> openWindows,
        @Schema(requiredMode=Schema.RequiredMode.REQUIRED) @ArraySchema(maxItems=100,schema=@Schema(implementation=WindowInput.class)) List<WindowInput> breaks){}
    @GetMapping public ResourceCalendar read(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
        @PathVariable CalendarResourceKind kind,@PathVariable UUID id,@PathVariable String date){
        return service.resourceCalendar(actor,tenantId,kind,id,day(date));
    }
    @io.swagger.v3.oas.annotations.Operation(description="ADMIN整日替换开放和休息区间。资源版本共用，陈旧或人员停用409。明确时区、半开区间、微秒精度；跨当地日期须拆分。未配置不表示开放，空开放集合表示明确关闭。尚不接预约影响或调度消费。",
        requestBody=@io.swagger.v3.oas.annotations.parameters.RequestBody(required=true,
        content=@Content(schema=@Schema(implementation=Replace.class))))
    @PutMapping public ResourceCalendar replace(@AuthenticationPrincipal Actor actor,@PathVariable UUID tenantId,
        @PathVariable CalendarResourceKind kind,@PathVariable UUID id,@PathVariable String date,@RequestBody JsonNode body){
        var v=body.path("expectedVersion");
        if(body.size()!=4 || !v.isIntegralNumber() || !v.canConvertToLong() || !body.path("zoneId").isTextual()) throw new IllegalArgumentException();
        return service.replaceResourceCalendar(actor,tenantId,kind,id,day(date),v.longValue(),body.get("zoneId").textValue(),
            windows(body.path("openWindows")),windows(body.path("breaks")));
    }
    private static LocalDate day(String value){
        if(!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || value.startsWith("0000")) throw new IllegalArgumentException();
        return LocalDate.parse(value);
    }
    private static List<CalendarWindow> windows(JsonNode values){
        if(!values.isArray() || values.size()>100) throw new IllegalArgumentException();
        var result=new ArrayList<CalendarWindow>();
        for(var value:values){
            if(value.size()!=2 || !value.path("start").isTextual() || !value.path("end").isTextual()) throw new IllegalArgumentException();
            result.add(new CalendarWindow(Instant.parse(value.get("start").textValue()),Instant.parse(value.get("end").textValue())));
        }
        return result;
    }
    @ExceptionHandler({IllegalArgumentException.class,DateTimeException.class}) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied(){}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing(){}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
}
