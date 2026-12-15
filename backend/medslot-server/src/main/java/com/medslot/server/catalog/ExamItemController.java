package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.*;
import java.net.URI;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/exam-items")
public class ExamItemController {
    private final IdentityService service;
    public ExamItemController(IdentityService service) { this.service=service; }

    private static String field(JsonNode body, String name) {
        if (!body.path(name).isTextual()) throw new IllegalArgumentException();
        return body.get(name).textValue();
    }
    @PostMapping
    public ResponseEntity<ExamItem> create(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId,
                                            @RequestBody JsonNode body) {
        if (body.size()!=4) throw new IllegalArgumentException();
        var item=service.createExamItem(actor,tenantId,field(body,"code"),field(body,"name"),
            field(body,"categoryCode"),field(body,"description"));
        return ResponseEntity.created(URI.create("/api/tenants/"+tenantId+"/exam-items/"+item.id())).body(item);
    }
    @GetMapping
    public ExamItemPage list(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId,
                             @RequestParam(defaultValue="50") int limit, @RequestParam(defaultValue="0") int offset) {
        return service.examItems(actor,tenantId,limit,offset);
    }
    @GetMapping("/{id}")
    public ExamItem read(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId, @PathVariable UUID id) {
        return service.examItem(actor,tenantId,id);
    }
    @GetMapping("/by-code/{code}")
    public ExamItem byCode(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId, @PathVariable String code) {
        return service.examItemByCode(actor,tenantId,code);
    }
    @PutMapping("/{id}")
    public ExamItem edit(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId, @PathVariable UUID id,
                          @RequestBody JsonNode body) {
        var version=body.path("expectedVersion");
        if(body.size()!=4 || !version.isIntegralNumber() || !version.canConvertToLong()) throw new IllegalArgumentException();
        return service.editExamItem(actor,tenantId,id,field(body,"name"),field(body,"categoryCode"),
            field(body,"description"),version.longValue());
    }
    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid() {}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN) void denied() {}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND) void missing() {}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict() {}
}
