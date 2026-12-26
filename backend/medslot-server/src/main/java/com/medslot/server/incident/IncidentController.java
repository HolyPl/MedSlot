package com.medslot.server.incident;

import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.IncidentService;
import com.medslot.infrastructure.incident.IncidentService.*;
import com.medslot.infrastructure.incident.RecoveryCaseService;
import com.medslot.infrastructure.incident.RecoveryCaseService.*;
import com.medslot.infrastructure.incident.RecoveryPlanService;
import com.medslot.infrastructure.incident.RecoveryPlanService.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * Module 7 official HTTP endpoints (D-M07-01 r1):
 * - POST /api/tenants/{tenantId}/incidents (OPERATOR or scoped EXAM_STAFF)
 * - GET  /api/tenants/{tenantId}/incidents (OPERATOR dept-scoped keyset list)
 * - GET  /api/tenants/{tenantId}/incidents/{incidentId} (OPERATOR dept-scoped detail + paginated impacts)
 * - POST /api/tenants/{tenantId}/incidents/{incidentId}/resource-recovery (OPERATOR staged V36 recovery)
 */
@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}/incidents")
@Tag(name = "Incidents", description = "Incident reporting, immediate authoritative blocking, multi-incident impact analysis, and staged resource recovery")
@SecurityRequirement(name = "bearerAuth")
public final class IncidentController {

    private final IncidentService incidentService;
    private final RecoveryPlanService recoveryPlanService;
    private final RecoveryCaseService recoveryCaseService;

    public IncidentController(IncidentService incidentService, RecoveryPlanService recoveryPlanService,
                              RecoveryCaseService recoveryCaseService) {
        this.incidentService = incidentService;
        this.recoveryPlanService = recoveryPlanService;
        this.recoveryCaseService = recoveryCaseService;
    }

    public record ResolveIncidentRequest(long expectedFactVersion, long expectedGeneration) {}

    public record GenerateRecoveryPlansRequest(long expectedGeneration) {}

    public record ReportIncidentRequest(
        String kind,
        String resourceKind,
        UUID resourceId,
        UUID sourceTaskId,
        Instant effectiveFrom,
        Instant effectiveTo,
        String reason
    ) {}

    public record RecoverResourceRequest(
        String targetStatus,
        long expectedIncidentVersion,
        long expectedResourceVersion,
        String reason
    ) {}

    @PostMapping
    @Operation(summary = "Report an incident with immediate authoritative resource blocking",
        description = "OPERATOR (dept-scoped) or EXAM_STAFF (own assigned task / self unavailability). Requires UUID Idempotency-Key.")
    @ApiResponse(responseCode = "201", description = "New incident created and authoritative block applied")
    @ApiResponse(responseCode = "200", description = "Idempotent replay or merged into active occurrence")
    public ResponseEntity<ReportResult> reportIncident(
        Authentication auth,
        @PathVariable UUID tenantId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody ReportIncidentRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var cmd = new ReportCommand(
            idempotencyKey, req.kind(), req.resourceKind(), req.resourceId(),
            req.sourceTaskId(), req.effectiveFrom(), req.effectiveTo(), req.reason());
        var res = incidentService.reportIncident(actor, tenantId, cmd);
        return ResponseEntity.status(res.httpStatus()).body(res);
    }

    @GetMapping
    @Operation(summary = "List incidents in the operator's department",
        description = "Keyset paginated by (reportedAt DESC, id DESC), default limit 20, max 50.")
    public ResponseEntity<IncidentListPage> listIncidents(
        Authentication auth,
        @PathVariable UUID tenantId,
        @RequestParam(name = "status", required = false) String status,
        @RequestParam(name = "cursorReportedAt", required = false) Instant cursorReportedAt,
        @RequestParam(name = "cursorId", required = false) UUID cursorId,
        @RequestParam(name = "limit", defaultValue = "20") int limit
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok(incidentService.listIncidents(actor, tenantId, status, cursorReportedAt, cursorId, limit));
    }

    @GetMapping("/{incidentId}")
    @Operation(summary = "Get incident detail, recovery input progress, and paginated impact classification",
        description = "Returns canonical group generation, digest, live staleness flag, D/H/P counts, and dept-scoped impacts.")
    public ResponseEntity<IncidentDetail> getIncidentDetail(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID incidentId,
        @RequestParam(name = "impactClass", required = false) String impactClass,
        @RequestParam(name = "cursorTaskId", required = false) UUID cursorTaskId,
        @RequestParam(name = "impactLimit", defaultValue = "20") int impactLimit
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok(incidentService.getIncidentDetail(actor, tenantId, incidentId, impactClass, cursorTaskId, impactLimit));
    }

    @PostMapping("/{incidentId}/resource-recovery")
    @Operation(summary = "Advance staged V36 resource recovery for an incident",
        description = "OPERATOR only. Enforces UNAVAILABLE -> RECOVERY_PENDING -> AVAILABLE and preserves block if another active incident holds the resource.")
    public ResponseEntity<RecoverResult> recoverResource(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID incidentId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody RecoverResourceRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var cmd = new RecoverCommand(idempotencyKey, req.targetStatus(),
            req.expectedIncidentVersion(), req.expectedResourceVersion(), req.reason());
        var res = incidentService.recoverIncidentResource(actor, tenantId, incidentId, cmd);
        return ResponseEntity.status(res.httpStatus()).body(res);
    }

    @PostMapping("/{incidentId}/recovery-plans")
    @Operation(summary = "Request or reuse minimum-perturbation recovery plan suggestions",
        description = "OPERATOR only. Enqueues or reuses a recovery solve job for the authorized incident group generation. Zero writes to bookings.")
    @ApiResponse(responseCode = "202", description = "Recovery solve job queued or reused")
    public ResponseEntity<GenerateJobResponse> generateRecoveryPlans(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID incidentId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody GenerateRecoveryPlansRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var res = recoveryPlanService.requestRecoveryPlans(actor, tenantId, incidentId, idempotencyKey, req.expectedGeneration());
        return ResponseEntity.status(res.httpStatus()).body(res);
    }

    @GetMapping("/{incidentId}/recovery-plans/{jobId}")
    @Operation(summary = "Get verified Top-1..3 recovery plan suggestions for a solve job",
        description = "OPERATOR only. Live staleness/expiry verification hides stale plans and returns effectiveState=STALE without mutating state.")
    public ResponseEntity<RecoveryJobDetail> getRecoveryPlans(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID incidentId,
        @PathVariable UUID jobId
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok(recoveryPlanService.getRecoveryPlans(actor, tenantId, incidentId, jobId));
    }

    @PostMapping("/{incidentId}/resolve")
    @Operation(summary = "Explicitly resolve an incident after verifying all impacted tasks and resource recovery",
        description = "OPERATOR only. Never auto-unblocks equipment/staff; requires all impacted tasks resolved or accepted handoff.")
    public ResponseEntity<ResolveIncidentResult> resolveIncident(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID incidentId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody ResolveIncidentRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var res = recoveryCaseService.resolveIncident(actor, tenantId, incidentId, idempotencyKey,
            new ResolveIncidentCommand(req.expectedFactVersion(), req.expectedGeneration()));
        return ResponseEntity.status(res.httpStatus()).body(res);
    }

    @ExceptionHandler(IncidentException.class)
    public ResponseEntity<Map<String, Object>> handleIncidentException(IncidentException ex) {
        return ResponseEntity.status(ex.httpStatus()).body(Map.of("code", ex.code(), "message", ex.getMessage()));
    }
}
