package com.medslot.server.identity;

import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.server.identity.IdentityConfiguration.DbPoolOverloadedException;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Fallback exception mapping (lowest precedence so controller-specific handlers win)
 * ensuring database clock uncertainty and pool overload never leak as HTTP 500 across any endpoint,
 * without altering any legitimate HTTP 409 conflict semantics (D-M06-01 §1 #2).
 */
@RestControllerAdvice
@Profile("identity")
@Order(Ordered.LOWEST_PRECEDENCE)
public final class ServerExceptionAdvice {
    private static final CacheControl NO_STORE = CacheControl.noStore();

    @ExceptionHandler(IdentityService.ClockUncertain.class)
    public ResponseEntity<Map<String, Object>> clockUncertain(IdentityService.ClockUncertain ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .cacheControl(NO_STORE)
            .body(Map.of(
                "code", "CLOCK_UNCERTAIN",
                "reason", "database clock uncertainty detected; retry safely",
                "canReplan", false));
    }

    @ExceptionHandler(DbPoolOverloadedException.class)
    public ResponseEntity<Map<String, Object>> poolOverloaded(DbPoolOverloadedException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .cacheControl(NO_STORE)
            .body(Map.of(
                "code", "DB_POOL_EXHAUSTED",
                "reason", "database connection pool overloaded; retry safely",
                "canReplan", false));
    }
}
