package com.bayer.ai.aidashboard.adaptive;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AdaptiveSqlEnablementGuardTest {
    @Test
    void disabledAlwaysRejects() {
        var guard = new AdaptiveSqlEnablementGuard(false, "default");
        assertThrows(IllegalStateException.class, () -> guard.requireAllowed("default"));
    }

    @Test
    void enabledWithEmptyAllowlistAllowsNonBlankConnection() {
        var guard = new AdaptiveSqlEnablementGuard(true, "");
        assertDoesNotThrow(() -> guard.requireAllowed("default"));
        assertThrows(SecurityException.class, () -> guard.requireAllowed(" "));
        assertThrows(SecurityException.class, () -> guard.requireAllowed(null));
    }

    @Test
    void exactConnectionAllowlist() {
        var guard = new AdaptiveSqlEnablementGuard(true, "default, staging");
        assertDoesNotThrow(() -> guard.requireAllowed("default"));
        assertDoesNotThrow(() -> guard.requireAllowed("staging"));
        assertThrows(SecurityException.class, () -> guard.requireAllowed("production"));
        assertThrows(SecurityException.class, () -> guard.requireAllowed("DEFAULT"));
        assertThrows(SecurityException.class, () -> guard.requireAllowed(null));
    }
}