package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.StaffResource;
import com.medslot.infrastructure.identity.IdentityService.StaffResourceKind;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.net.URI;

@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/departments/{departmentId}/staff/{staffId}/resource")
public class StaffResourceController {
    private final IdentityService service;

    public StaffResourceController(IdentityService service) {
        this.service = service;
    }

    @GetMapping
    public StaffResource read(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId,
                              @PathVariable UUID departmentId, @PathVariable UUID staffId) {
        return service.staffResource(actor, tenantId, departmentId, staffId);
    }

    private static StaffResourceKind kind(JsonNode body) {
        if (!body.path("kind").isTextual()) throw new IllegalArgumentException();
        return StaffResourceKind.valueOf(body.get("kind").textValue());
    }

    @PostMapping
    public ResponseEntity<StaffResource> create(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId,
                                                @PathVariable UUID departmentId, @PathVariable UUID staffId,
                                                @RequestBody JsonNode body) {
        if (body.size() != 1) throw new IllegalArgumentException();
        var resource = service.createStaffResource(actor, tenantId, departmentId, staffId, kind(body));
        return ResponseEntity.created(URI.create("/api/tenants/" + tenantId + "/departments/"
            + departmentId + "/staff/" + staffId + "/resource")).body(resource);
    }

    @PutMapping
    public StaffResource edit(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId,
                              @PathVariable UUID departmentId, @PathVariable UUID staffId,
                              @RequestBody JsonNode body) {
        var version = body.path("expectedVersion");
        if (body.size() != 2 || !version.isIntegralNumber() || !version.canConvertToLong()) {
            throw new IllegalArgumentException();
        }
        return service.editStaffResource(actor, tenantId, departmentId, staffId, kind(body), version.longValue());
    }

    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    void invalid() {}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN)
    void denied() {}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND)
    void missing() {}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}
}
