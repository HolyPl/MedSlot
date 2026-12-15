package com.medslot.server.identity;

import com.medslot.infrastructure.identity.IdentityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Single-instance maintenance loop for expired sessions and stale login-throttle rows.
 * Multi-instance deployments must use the project job/lease mechanism instead of assuming one scheduler.
 */
@Component
@Profile("identity")
@ConditionalOnProperty(name="medslot.auth.cleanup.enabled", havingValue="true", matchIfMissing=true)
public class AuthMaintenance {
    private static final Logger log=LoggerFactory.getLogger(AuthMaintenance.class);
    private final IdentityService service;
    private final int retentionDays;

    public AuthMaintenance(IdentityService service,
                           @Value("${medslot.auth.session-retention-days:7}") int retentionDays) {
        if(retentionDays<1 || retentionDays>3650) throw new IllegalArgumentException("Invalid session retention");
        this.service=service;
        this.retentionDays=retentionDays;
    }

    @Scheduled(fixedDelayString="${medslot.auth.cleanup.fixed-delay-ms:3600000}",
        initialDelayString="${medslot.auth.cleanup.initial-delay-ms:300000}")
    public void cleanup() {
        try {
            var result=service.cleanupAuthState(retentionDays);
            log.info("Auth cleanup completed: sessions={} throttleRows={}",result.sessions(),result.throttleRows());
        } catch(RuntimeException failure) {
            // Never log credentials or tokens; keep the scheduler alive for the next bounded run.
            log.warn("Auth cleanup failed: {}",failure.getClass().getSimpleName());
        }
    }
}
