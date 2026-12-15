package com.medslot.server.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.identity.IdentityService.EquipmentCapabilities;
import java.util.ArrayList;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/departments/{departmentId}/equipment/{id}/capabilities")
public class EquipmentCapabilityController {
    private final IdentityService service;

    public EquipmentCapabilityController(IdentityService service) {
        this.service = service;
    }

    @GetMapping
    public EquipmentCapabilities read(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId,
                                      @PathVariable UUID departmentId, @PathVariable UUID id) {
        return service.equipmentCapabilities(actor, tenantId, departmentId, id);
    }

    @PutMapping
    public EquipmentCapabilities replace(@AuthenticationPrincipal Actor actor, @PathVariable UUID tenantId,
                                         @PathVariable UUID departmentId, @PathVariable UUID id,
                                         @RequestBody JsonNode body) {
        // Reject coercion of fractional versions and accidental omissions on full replacement.
        var version = body.path("expectedVersion");
        var codes = body.path("codes");
        if (body.size() != 2 || !version.isIntegralNumber() || !version.canConvertToLong()
                || !codes.isArray() || codes.size() > 100) throw new IllegalArgumentException();
        var values = new ArrayList<String>();
        for (var code : codes) {
            if (!code.isTextual()) throw new IllegalArgumentException();
            values.add(code.textValue());
        }
        return service.replaceEquipmentCapabilities(actor, tenantId, departmentId, id, version.longValue(), values);
    }

    @ExceptionHandler(IllegalArgumentException.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    void invalid() {}
    @ExceptionHandler(IdentityService.Denied.class) @ResponseStatus(HttpStatus.FORBIDDEN)
    void denied() {}
    @ExceptionHandler(IdentityService.NotFound.class) @ResponseStatus(HttpStatus.NOT_FOUND)
    void missing() {}
    @ExceptionHandler(IdentityService.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT)
    void stale() {}
}
