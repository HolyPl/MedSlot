package com.medslot.server.identity;

import com.medslot.infrastructure.identity.IdentityService;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthMaintenanceTest {
    @Test void cleanupDelegatesWithConfiguredRetention() {
        var service=mock(IdentityService.class);
        when(service.cleanupAuthState(7)).thenReturn(new IdentityService.CleanupResult(2,1));
        new AuthMaintenance(service,7).cleanup();
        verify(service).cleanupAuthState(7);
    }

    @Test void cleanupFailureDoesNotKillScheduler() {
        var service=mock(IdentityService.class);
        when(service.cleanupAuthState(7)).thenThrow(new IllegalStateException("synthetic cleanup failure"));
        assertDoesNotThrow(()->new AuthMaintenance(service,7).cleanup());
        verify(service).cleanupAuthState(7);
    }

    @Test void invalidRetentionRejected() {
        assertThrows(IllegalArgumentException.class,()->new AuthMaintenance(mock(IdentityService.class),0));
        assertThrows(IllegalArgumentException.class,()->new AuthMaintenance(mock(IdentityService.class),3651));
    }
}
