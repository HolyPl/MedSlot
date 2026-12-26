package com.medslot.server.incident;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import com.medslot.infrastructure.incident.IncidentService.IncidentException;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService;
import com.medslot.infrastructure.incident.RecoveryAuthorizationService.*;
import com.medslot.infrastructure.incident.RecoveryCaseService;
import com.medslot.infrastructure.incident.RecoveryCaseService.*;
import com.medslot.infrastructure.incident.RecoveryPublishService;
import com.medslot.infrastructure.incident.RecoveryPublishService.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * D-M07-03A r1 HTTP endpoints for recovery review, dual-operator approval, and patient consent:
 * - POST /api/tenants/{tenantId}/recovery-reviews
 * - GET  /api/tenants/{tenantId}/recovery-reviews
 * - GET  /api/tenants/{tenantId}/recovery-reviews/{reviewId}
 * - POST /api/tenants/{tenantId}/recovery-reviews/{reviewId}/decisions
 * - GET  /api/tenants/{tenantId}/me/recovery-consents
 * - GET  /api/tenants/{tenantId}/me/recovery-consents/{requestId}
 * - POST /api/tenants/{tenantId}/me/recovery-consents/{requestId}/decisions
 */
@RestController
@Profile("identity")
@RequestMapping("/api/tenants/{tenantId}")
@Tag(name = "RecoveryAuthorization", description = "Operator recovery review, dual approval, and independent per-patient consent")
@SecurityRequirement(name = "bearerAuth")
public final class RecoveryAuthorizationController {

    private static final CacheControl NO_STORE = CacheControl.noStore();

    private final RecoveryAuthorizationService service;
    private final RecoveryPublishService publishService;
    private final RecoveryCaseService caseService;

    public RecoveryAuthorizationController(
        RecoveryAuthorizationService service,
        RecoveryPublishService publishService,
        RecoveryCaseService caseService
    ) {
        this.service = service;
        this.publishService = publishService;
        this.caseService = caseService;
    }

    public static final class SubmitReviewRequest {
        public UUID incidentId;
        public UUID jobId;
        public UUID planId;
        public String planDigest;
        public long expectedGeneration;

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IncidentException(400, "INVALID_REQUEST", "Unknown request field: " + name);
        }
    }

    public static final class ReviewDecisionRequest {
        public String action;
        public String authDigest;
        public long expectedVersion;
        public String reasonCode;
        public String reasonDetail;

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IncidentException(400, "INVALID_REQUEST", "Unknown request field: " + name);
        }
    }

    public static final class ConsentDecisionRequest {
        public String action;
        public String viewDigest;
        public long expectedVersion;
        public String reasonCode;
        public String reasonDetail;

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IncidentException(400, "INVALID_REQUEST", "Unknown request field: " + name);
        }
    }

    public static final class CommitReviewRequest {
        public String authDigest;
        public long expectedVersion;

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IncidentException(400, "INVALID_REQUEST", "Unknown request field: " + name);
        }
    }

    public static final class CaseActionRequest {
        public String action;
        public long expectedVersion;
        public UUID targetPrincipalId;
        public String resolutionType;
        public UUID resolutionRefId;
        public String note;

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IncidentException(400, "INVALID_REQUEST", "Unknown request field: " + name);
        }
    }

    @PostMapping("/recovery-reviews")
    @Operation(summary = "Submit a verified full-recovery plan for dual-operator review",
        description = "OPERATOR only (dept-scoped). Requires institutional policy enabled, verified plan digest, and Idempotency-Key.")
    @ApiResponse(responseCode = "201", description = "Recovery review submitted")
    @ApiResponse(responseCode = "200", description = "Idempotent replay")
    public ResponseEntity<ReviewActionResult> submitReview(
        Authentication auth,
        @PathVariable UUID tenantId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody SubmitReviewRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var res = service.submitReview(actor, tenantId, idempotencyKey,
            new SubmitReviewCommand(req.incidentId, req.jobId, req.planId, req.planDigest, req.expectedGeneration));
        return ResponseEntity.status(res.httpStatus()).body(res);
    }

    @GetMapping("/recovery-reviews")
    @Operation(summary = "List recovery reviews in the operator's department",
        description = "OPERATOR only. Keyset paginated by (createdAt DESC, id DESC), default limit 20, max 50.")
    public ResponseEntity<ReviewListPage> listReviews(
        Authentication auth,
        @PathVariable UUID tenantId,
        @RequestParam(name = "status", required = false) String status,
        @RequestParam(name = "cursorCreatedAt", required = false) Instant cursorCreatedAt,
        @RequestParam(name = "cursorId", required = false) UUID cursorId,
        @RequestParam(name = "limit", defaultValue = "20") int limit
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok(service.listReviews(actor, tenantId, status, cursorCreatedAt, cursorId, limit));
    }

    @GetMapping("/recovery-reviews/{reviewId}")
    @Operation(summary = "Get recovery review details, consent progress, and decision audit",
        description = "OPERATOR only (dept-scoped). Read-only live staleness/expiry computation.")
    public ResponseEntity<ReviewDetailView> getReview(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID reviewId
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok(service.getReview(actor, tenantId, reviewId));
    }

    @PostMapping("/recovery-reviews/{reviewId}/decisions")
    @Operation(summary = "Approve, reject, withdraw, or revoke a recovery review",
        description = "OPERATOR only. APPROVE/REJECT require a different operator from initiator. Requires authDigest, expectedVersion, and Idempotency-Key.")
    public ResponseEntity<ReviewActionResult> decideReview(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID reviewId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody ReviewDecisionRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var res = service.decideReview(actor, tenantId, reviewId, idempotencyKey,
            new ReviewDecisionCommand(req.action, req.authDigest, req.expectedVersion, req.reasonCode, req.reasonDetail));
        return ResponseEntity.status(res.httpStatus()).body(res);
    }

    @GetMapping("/me/recovery-consents")
    @Operation(summary = "List the authenticated patient's own recovery consent requests",
        description = "PATIENT only. Returns only this patient's own change projections (Cache-Control: no-store).")
    public ResponseEntity<PatientConsentListPage> listMyConsents(
        Authentication auth,
        @PathVariable UUID tenantId,
        @RequestParam(name = "decision", required = false) String decision,
        @RequestParam(name = "cursorCreatedAt", required = false) Instant cursorCreatedAt,
        @RequestParam(name = "cursorId", required = false) UUID cursorId,
        @RequestParam(name = "limit", defaultValue = "20") int limit
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok().cacheControl(NO_STORE)
            .body(service.listMyConsents(actor, tenantId, decision, cursorCreatedAt, cursorId, limit));
    }

    @GetMapping("/me/recovery-consents/{requestId}")
    @Operation(summary = "Get a specific recovery consent request for the authenticated patient",
        description = "PATIENT only. Returns 404 for unknown or other patients' requests (Cache-Control: no-store).")
    public ResponseEntity<PatientConsentView> getMyConsent(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID requestId
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok().cacheControl(NO_STORE)
            .body(service.getMyConsent(actor, tenantId, requestId));
    }

    @PostMapping("/me/recovery-consents/{requestId}/decisions")
    @Operation(summary = "Accept, decline, or revoke the authenticated patient's recovery consent",
        description = "PATIENT only. Transitions review to AUTHORIZED_PENDING_COMMIT only when all affected patients accept; does NOT mutate bookings.")
    public ResponseEntity<ConsentActionResult> decideConsent(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID requestId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody ConsentDecisionRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var res = service.decideConsent(actor, tenantId, requestId, idempotencyKey,
            new ConsentDecisionCommand(req.action, req.viewDigest, req.expectedVersion, req.reasonCode, req.reasonDetail));
        return ResponseEntity.status(res.httpStatus()).cacheControl(NO_STORE).body(res);
    }

    @PostMapping("/recovery-reviews/{reviewId}/commit")
    @Operation(summary = "Atomically publish an authorized multi-appointment recovery review",
        description = "OPERATOR only (initiator or approver). Consumes AUTHORIZED_PENDING_COMMIT once, swaps allocations with GiST intact, applies net deltas, and emits versioned events.")
    public ResponseEntity<CommitReviewResult> commitReview(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID reviewId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody CommitReviewRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var res = publishService.commitReview(actor, tenantId, reviewId, idempotencyKey,
            new CommitReviewCommand(req.authDigest, req.expectedVersion));
        return ResponseEntity.status(res.httpStatus()).cacheControl(NO_STORE).body(res);
    }

    @GetMapping("/recovery-cases")
    @Operation(summary = "List incident-scoped manual recovery cases in the operator's department",
        description = "OPERATOR only. Keyset paginated by (createdAt DESC, id DESC), default limit 20, max 50.")
    public ResponseEntity<RecoveryCaseListPage> listCases(
        Authentication auth,
        @PathVariable UUID tenantId,
        @RequestParam(name = "incidentId", required = false) UUID incidentId,
        @RequestParam(name = "status", required = false) String status,
        @RequestParam(name = "cursorCreatedAt", required = false) Instant cursorCreatedAt,
        @RequestParam(name = "cursorId", required = false) UUID cursorId,
        @RequestParam(name = "limit", defaultValue = "20") int limit
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok().cacheControl(NO_STORE)
            .body(caseService.listCases(actor, tenantId, incidentId, status, cursorCreatedAt, cursorId, limit));
    }

    @GetMapping("/recovery-cases/{caseId}")
    @Operation(summary = "Get details and append-only action history of a manual recovery case",
        description = "OPERATOR only (dept-scoped).")
    public ResponseEntity<RecoveryCaseDetail> getCase(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID caseId
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        return ResponseEntity.ok().cacheControl(NO_STORE).body(caseService.getCase(actor, tenantId, caseId));
    }

    @PostMapping("/recovery-cases/{caseId}/actions")
    @Operation(summary = "Assign, accept, annotate, request replan, or close a manual recovery case",
        description = "OPERATOR only. Server validates assignee authority and database evidence for CLOSE.")
    public ResponseEntity<CaseActionResult> actOnCase(
        Authentication auth,
        @PathVariable UUID tenantId,
        @PathVariable UUID caseId,
        @RequestHeader(name = "Idempotency-Key") UUID idempotencyKey,
        @RequestBody CaseActionRequest req
    ) {
        Actor actor = (Actor) auth.getPrincipal();
        var res = caseService.actOnCase(actor, tenantId, caseId, idempotencyKey,
            new CaseActionCommand(req.action, req.expectedVersion, req.targetPrincipalId,
                req.resolutionType, req.resolutionRefId, req.note));
        return ResponseEntity.status(res.httpStatus()).cacheControl(NO_STORE).body(res);
    }

    @ExceptionHandler(IncidentException.class)
    public ResponseEntity<Map<String, Object>> handleIncidentException(IncidentException ex) {
        return ResponseEntity.status(ex.httpStatus()).body(Map.of("code", ex.code(), "message", ex.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_REQUEST", "message", "Malformed or unknown request field"));
    }
}
