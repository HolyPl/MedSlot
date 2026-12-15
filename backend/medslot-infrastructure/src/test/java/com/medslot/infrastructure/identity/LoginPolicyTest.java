package com.medslot.infrastructure.identity;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LoginPolicyTest {
    @Test void defaultsAreBoundedAndStable() {
        var policy=IdentityService.LoginPolicy.defaults();
        assertEquals(5,policy.maxFailures());
        assertEquals(900,policy.windowSeconds());
        assertEquals(900,policy.blockSeconds());
    }

    @Test void rejectsOutOfRangeValues() {
        assertThrows(IllegalArgumentException.class,()->new IdentityService.LoginPolicy(0,900,900));
        assertThrows(IllegalArgumentException.class,()->new IdentityService.LoginPolicy(101,900,900));
        assertThrows(IllegalArgumentException.class,()->new IdentityService.LoginPolicy(5,0,900));
        assertThrows(IllegalArgumentException.class,()->new IdentityService.LoginPolicy(5,900,0));
        assertThrows(IllegalArgumentException.class,()->new IdentityService.LoginPolicy(5,900,86401));
    }

    @Test void acceptsConfiguredBounds() {
        var policy=new IdentityService.LoginPolicy(1,1,1);
        assertEquals(1,policy.maxFailures());
        assertEquals(1,policy.windowSeconds());
        assertEquals(1,policy.blockSeconds());
    }
}
