package com.medslot.server.agent;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.agent.AgentPatientExecutionService;
import com.medslot.infrastructure.agent.AgentPatientExecutionService.*;
import com.medslot.infrastructure.identity.IdentityService.Actor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * D-M08-06 r1 §3.1: Patient self-service formal booking & change execution HTTP controller.
 *
 * <p>Registered ONLY when {@code medslot.agent.patient-execution.enabled=true} AND
 * {@code medslot.agent.ro-stream.enabled=true} under {@code identity} profile (default OFF).
 * Strictly enforces: Bearer PATIENT auth only (no query token), {@code Cache-Control: no-store},
 * streaming 16 KiB+1 payload cap, strict JSON (no duplicate keys / no unknown fields),
 * mandatory {@code Idempotency-Key} UUID on all POSTs, and request-scoped single-step execution.
 */
@RestController
@Profile("identity")
@ConditionalOnExpression("'${medslot.agent.ro-stream.enabled:false}' == 'true' && '${medslot.agent.patient-execution.enabled:false}' == 'true'")
@RequestMapping("/api/tenants/{tenantId}/agent-executions")
@Tag(name = "Agent Patient Execution", description = "Patient self-service formal booking & change execution with explicit H/C/G authorization")
public class AgentPatientExecutionController {

    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final ObjectMapper STRICT_JSON = createStrictMapper();

    private final AgentPatientExecutionService execService;

    public AgentPatientExecutionController(AgentPatientExecutionService execService) {
        this.execService = Objects.requireNonNull(execService, "execService");
    }

    private static ObjectMapper createStrictMapper() {
        JsonFactory jf = new JsonFactory();
        jf.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        ObjectMapper m = new ObjectMapper(jf);
        m.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
        m.configure(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, true);
        return m;
    }

    // ---- Structured OpenAPI Request DTOs ----

    @Schema(name = "PrepareBookingExecutionRequest", description = "Prepare formal booking options from a VALID TRIAL_READY read-only run")
    public record PrepareBookingRequest(
        @Schema(description = "Source read-only negotiation run UUID", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID sourceRunId,
        @Schema(description = "Expected source runVersion as positive decimal string", example = "2", requiredMode = Schema.RequiredMode.REQUIRED)
        String expectedRunVersion
    ) {}

    @Schema(name = "PrepareChangeExecutionRequest", description = "Prepare formal reschedule or full remaining cancel preview for an owned appointment")
    public record PrepareChangeRequest(
        @Schema(description = "Target appointment UUID owned by authenticated patient", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID appointmentId,
        @Schema(description = "Expected appointment version as positive decimal string", example = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        String expectedAppointmentVersion,
        @Schema(description = "Patient natural-language change or cancel request", example = "把预约改到明天下午", requiredMode = Schema.RequiredMode.REQUIRED)
        String utterance,
        @Schema(description = "Optional explicit target exam_task UUIDs (must not contain duplicates)")
        List<UUID> targetTaskIds
    ) {}

    @Schema(name = "IssueChallengeRequest", description = "Issue an explicit time-bounded authorization challenge for a concrete formal option")
    public record IssueChallengeRequest(
        @Schema(description = "Expected execution stageVersion as positive decimal string", example = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        String expectedStageVersion,
        @Schema(description = "Concrete action to authorize", allowableValues = {"CREATE_HOLD", "CONFIRM", "RESCHEDULE", "CANCEL"}, requiredMode = Schema.RequiredMode.REQUIRED)
        String action,
        @Schema(description = "Concrete option UUID (planId, holdId, or changeId)", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID optionId
    ) {}

    @Schema(name = "SubmitExecutionDecisionRequest", description = "Explicitly ACCEPT or REJECT an open authorization challenge")
    public record SubmitDecisionRequest(
        @Schema(description = "Expected execution stageVersion as positive decimal string", example = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        String expectedStageVersion,
        @Schema(description = "Open challenge UUID", requiredMode = Schema.RequiredMode.REQUIRED)
        UUID challengeId,
        @Schema(description = "Exact 64-hex viewDigest shown to the patient", requiredMode = Schema.RequiredMode.REQUIRED)
        String viewDigest,
        @Schema(description = "Explicit patient decision", allowableValues = {"ACCEPT", "REJECT"}, requiredMode = Schema.RequiredMode.REQUIRED)
        String decision
    ) {}

    @Schema(name = "ControlExecutionRequest", description = "Explicitly STOP or RECOVER an execution run")
    public record ControlExecutionRequest(
        @Schema(description = "Expected execution stageVersion as positive decimal string", example = "1", requiredMode = Schema.RequiredMode.REQUIRED)
        String expectedStageVersion,
        @Schema(description = "Control action", allowableValues = {"STOP", "RECOVER"}, requiredMode = Schema.RequiredMode.REQUIRED)
        String action
    ) {}

    @Schema(name = "ExecutionCommandResponse", description = "Execution command response with authoritative state and optional challenge")
    public record ExecutionCommandResponse(
        boolean replayed,
        ExecutionSnapshot execution,
        ChallengeView challenge
    ) {}

    // =========================================================================
    // 1. POST /bookings
    // =========================================================================

    @PostMapping(value = "/bookings", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Prepare formal booking options from a VALID read-only run",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                schema = @Schema(implementation = PrepareBookingRequest.class))),
        responses = {
            @ApiResponse(responseCode = "201", description = "Formal booking options prepared (no capacity held)"),
            @ApiResponse(responseCode = "400", description = "Invalid request or header"),
            @ApiResponse(responseCode = "403", description = "Forbidden or origin login mismatch"),
            @ApiResponse(responseCode = "409", description = "Source run stale/version mismatch or idempotency conflict")
        })
    public ResponseEntity<?> prepareBooking(
        @PathVariable UUID tenantId,
        @Parameter(description = "Idempotency-Key UUID", required = true)
        @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader,
        Authentication auth,
        HttpServletRequest request
    ) {
        rejectQueryToken(request);
        UUID idemKey = parseRequiredUuidHeader(idemHeader, "Idempotency-Key");
        PrepareBookingRequest body = parseStrictStreamingBody(request, PrepareBookingRequest.class);
        long expVer = parsePositiveDecimal(body.expectedRunVersion(), "expectedRunVersion");
        CommandOutcome out = execService.prepareBooking(requireActor(auth), tenantId, idemKey, body.sourceRunId(), expVer);
        return ResponseEntity.status(out.httpStatus())
            .headers(noStoreHeaders())
            .location(URI.create("/api/tenants/" + tenantId + "/agent-executions/" + out.execution().executionId()))
            .body(new ExecutionCommandResponse(out.replayed(), out.execution(), out.challenge()));
    }

    // =========================================================================
    // 2. POST /changes
    // =========================================================================

    @PostMapping(value = "/changes", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Prepare formal reschedule or full remaining cancel preview",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                schema = @Schema(implementation = PrepareChangeRequest.class))),
        responses = {
            @ApiResponse(responseCode = "201", description = "Formal change options prepared"),
            @ApiResponse(responseCode = "200", description = "Clarification required (no authorization created)"),
            @ApiResponse(responseCode = "400", description = "Invalid input"),
            @ApiResponse(responseCode = "409", description = "Appointment version mismatch or conflict")
        })
    public ResponseEntity<?> prepareChange(
        @PathVariable UUID tenantId,
        @Parameter(description = "Idempotency-Key UUID", required = true)
        @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader,
        Authentication auth,
        HttpServletRequest request
    ) {
        rejectQueryToken(request);
        UUID idemKey = parseRequiredUuidHeader(idemHeader, "Idempotency-Key");
        PrepareChangeRequest body = parseStrictStreamingBody(request, PrepareChangeRequest.class);
        long expVer = parsePositiveDecimal(body.expectedAppointmentVersion(), "expectedAppointmentVersion");
        CommandOutcome out = execService.prepareChange(requireActor(auth), tenantId, idemKey,
            body.appointmentId(), expVer, body.utterance(), body.targetTaskIds());
        var resp = ResponseEntity.status(out.httpStatus()).headers(noStoreHeaders());
        if (out.execution() != null) {
            resp.location(URI.create("/api/tenants/" + tenantId + "/agent-executions/" + out.execution().executionId()));
        }
        return resp.body(new ExecutionCommandResponse(out.replayed(), out.execution(), out.challenge()));
    }

    // =========================================================================
    // 3. GET /{executionId}
    // =========================================================================

    @GetMapping(value = "/{executionId}", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Read-only query of execution state, formal options, and authoritative result",
        responses = {
            @ApiResponse(responseCode = "200", description = "Authoritative read-only execution snapshot"),
            @ApiResponse(responseCode = "403", description = "Forbidden or origin login mismatch"),
            @ApiResponse(responseCode = "404", description = "Execution not found")
        })
    public ResponseEntity<ExecutionSnapshot> getExecution(
        @PathVariable UUID tenantId,
        @PathVariable UUID executionId,
        Authentication auth,
        HttpServletRequest request
    ) {
        rejectQueryToken(request);
        ExecutionSnapshot snap = execService.getExecution(requireActor(auth), tenantId, executionId);
        return ResponseEntity.ok().headers(noStoreHeaders()).body(snap);
    }

    // =========================================================================
    // 4. POST /{executionId}/challenges
    // =========================================================================

    @PostMapping(value = "/{executionId}/challenges", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Issue a concrete H/C/G authorization challenge for a selected formal option",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                schema = @Schema(implementation = IssueChallengeRequest.class))),
        responses = {
            @ApiResponse(responseCode = "201", description = "Challenge issued (zero capacity deducted)"),
            @ApiResponse(responseCode = "409", description = "Stage version mismatch or option unavailable")
        })
    public ResponseEntity<?> issueChallenge(
        @PathVariable UUID tenantId,
        @PathVariable UUID executionId,
        @Parameter(description = "Idempotency-Key UUID", required = true)
        @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader,
        Authentication auth,
        HttpServletRequest request
    ) {
        rejectQueryToken(request);
        UUID idemKey = parseRequiredUuidHeader(idemHeader, "Idempotency-Key");
        IssueChallengeRequest body = parseStrictStreamingBody(request, IssueChallengeRequest.class);
        long expVer = parsePositiveDecimal(body.expectedStageVersion(), "expectedStageVersion");
        CommandOutcome out = execService.issueChallenge(requireActor(auth), tenantId, idemKey,
            executionId, expVer, body.action(), body.optionId());
        return ResponseEntity.status(out.httpStatus())
            .headers(noStoreHeaders())
            .body(new ExecutionCommandResponse(out.replayed(), out.execution(), out.challenge()));
    }

    // =========================================================================
    // 5. POST /{executionId}/decisions
    // =========================================================================

    @PostMapping(value = "/{executionId}/decisions", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Explicitly ACCEPT or REJECT an open challenge (advances at most ONE action)",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                schema = @Schema(implementation = SubmitDecisionRequest.class))),
        responses = {
            @ApiResponse(responseCode = "200", description = "Decision applied and authoritative result reconciled"),
            @ApiResponse(responseCode = "202", description = "Authorized action pending authoritative reconciliation"),
            @ApiResponse(responseCode = "409", description = "Challenge expired/consumed/digest mismatch or resource conflict")
        })
    public ResponseEntity<?> submitDecision(
        @PathVariable UUID tenantId,
        @PathVariable UUID executionId,
        @Parameter(description = "Idempotency-Key UUID", required = true)
        @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader,
        Authentication auth,
        HttpServletRequest request
    ) {
        rejectQueryToken(request);
        UUID idemKey = parseRequiredUuidHeader(idemHeader, "Idempotency-Key");
        SubmitDecisionRequest body = parseStrictStreamingBody(request, SubmitDecisionRequest.class);
        long expVer = parsePositiveDecimal(body.expectedStageVersion(), "expectedStageVersion");
        CommandOutcome out = execService.submitDecision(requireActor(auth), tenantId, idemKey,
            executionId, expVer, body.challengeId(), body.viewDigest(), body.decision());
        var resp = ResponseEntity.status(out.httpStatus()).headers(noStoreHeaders());
        if (out.httpStatus() == 202) {
            resp.location(URI.create("/api/tenants/" + tenantId + "/agent-executions/" + executionId));
        }
        return resp.body(new ExecutionCommandResponse(out.replayed(), out.execution(), out.challenge()));
    }

    // =========================================================================
    // 6. POST /{executionId}/controls
    // =========================================================================

    @PostMapping(value = "/{executionId}/controls", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Explicitly STOP or RECOVER an execution run",
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                schema = @Schema(implementation = ControlExecutionRequest.class))),
        responses = {
            @ApiResponse(responseCode = "200", description = "Control action applied"),
            @ApiResponse(responseCode = "409", description = "Stage version mismatch or protected terminal state")
        })
    public ResponseEntity<?> controlExecution(
        @PathVariable UUID tenantId,
        @PathVariable UUID executionId,
        @Parameter(description = "Idempotency-Key UUID", required = true)
        @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader,
        Authentication auth,
        HttpServletRequest request
    ) {
        rejectQueryToken(request);
        UUID idemKey = parseRequiredUuidHeader(idemHeader, "Idempotency-Key");
        ControlExecutionRequest body = parseStrictStreamingBody(request, ControlExecutionRequest.class);
        long expVer = parsePositiveDecimal(body.expectedStageVersion(), "expectedStageVersion");
        CommandOutcome out = execService.controlExecution(requireActor(auth), tenantId, idemKey,
            executionId, expVer, body.action());
        return ResponseEntity.status(out.httpStatus())
            .headers(noStoreHeaders())
            .body(new ExecutionCommandResponse(out.replayed(), out.execution(), out.challenge()));
    }

    // =========================================================================
    // Exception Handler & Strict Streaming Input Guards
    // =========================================================================

    @ExceptionHandler(ExecutionException.class)
    public ResponseEntity<Map<String, Object>> handleExecException(ExecutionException ex) {
        return ResponseEntity.status(ex.status())
            .headers(noStoreHeaders())
            .body(Map.of("code", ex.code(), "message", Objects.toString(ex.getMessage(), ex.code())));
    }

    private static HttpHeaders noStoreHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setCacheControl(CacheControl.noStore());
        h.add("Pragma", "no-cache");
        return h;
    }

    private static Actor requireActor(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof Actor a)) {
            throw new ExecutionException(401, "UNAUTHENTICATED", "Bearer authentication required");
        }
        return a;
    }

    private static void rejectQueryToken(HttpServletRequest req) {
        if (req.getParameter("token") != null || req.getParameter("access_token") != null) {
            throw new ExecutionException(400, "QUERY_TOKEN_FORBIDDEN", "Bearer token must not be passed in URL query");
        }
    }

    private static UUID parseRequiredUuidHeader(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            throw new ExecutionException(400, "MISSING_IDEMPOTENCY_KEY", name + " header is required");
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            throw new ExecutionException(400, "INVALID_IDEMPOTENCY_KEY", name + " must be a valid UUID");
        }
    }

    private static long parsePositiveDecimal(String raw, String field) {
        if (raw == null || !raw.matches("^[1-9][0-9]{0,18}$")) {
            throw new ExecutionException(400, "INVALID_VERSION", field + " must be a positive decimal string");
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new ExecutionException(400, "INVALID_VERSION", field + " out of range");
        }
    }

    private static <T> T parseStrictStreamingBody(HttpServletRequest req, Class<T> type) {
        try (InputStream in = req.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new ExecutionException(413, "PAYLOAD_TOO_LARGE", "Request body exceeds 16 KiB limit");
                }
                out.write(buf, 0, n);
            }
            if (total == 0) {
                throw new ExecutionException(400, "EMPTY_BODY", "Request body is required");
            }
            return STRICT_JSON.readValue(out.toByteArray(), type);
        } catch (ExecutionException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ExecutionException(400, "INVALID_JSON", "Malformed, unknown-field, or duplicate-key JSON");
        }
    }
}
