package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/exam-items/{id}/service-duration")
public class ExamItemDurationController {
    private final IdentityService service;
    public ExamItemDurationController(IdentityService service) { this.service=service; }

    @GetMapping
    public ExamItemDuration read(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId, @PathVariable UUID id) {
        return service.examItemDuration(actor,tenantId,id);
    }
    @PutMapping
    public ExamItemDuration edit(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId, @PathVariable UUID id,
                                 @RequestBody JsonNode body) {
        var seconds=body.path("serviceDurationSeconds");
        var version=body.path("expectedVersion");
        if(body.size()!=2 || !seconds.isIntegralNumber() || !seconds.canConvertToInt()
                || !version.isIntegralNumber() || !version.canConvertToLong()) throw new IllegalArgumentException();
        return service.editExamItemDuration(actor,tenantId,id,seconds.intValue(),version.longValue());
    }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid() {}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied() {}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing() {}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict() {}
}
