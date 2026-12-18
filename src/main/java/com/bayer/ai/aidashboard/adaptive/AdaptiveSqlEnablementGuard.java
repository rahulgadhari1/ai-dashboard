package com.bayer.ai.aidashboard.adaptive;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Automatically enables adaptive SQL for any valid connection unless restricted
 * via dashboard.adaptive.allowed-connections or disabled via dashboard.adaptive.enabled=false.
 */
@Component
public class AdaptiveSqlEnablementGuard {
    private final boolean enabled;
    private final Set<String> allowed;
    private final DatabaseConnectionRegistry connectionRegistry;

    public AdaptiveSqlEnablementGuard(boolean enabled, String connections) {
        this(enabled, connections, null);
    }

    @Autowired
    public AdaptiveSqlEnablementGuard(
            @Value("${dashboard.adaptive.enabled:true}") boolean enabled,
            @Value("${dashboard.adaptive.allowed-connections:}") String connections,
            DatabaseConnectionRegistry connectionRegistry) {
        this.enabled = enabled;
        this.allowed = connections == null ? Set.of() : Arrays.stream(connections.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        this.connectionRegistry = connectionRegistry;
    }

    public void requireAllowed(String connectionId) {
        if (!enabled) {
            throw new IllegalStateException("Adaptive SQL is disabled");
        }
        if (connectionId == null || connectionId.isBlank()) {
            throw new SecurityException("Adaptive SQL connection is not authorized");
        }
        if (!allowed.isEmpty()) {
            if (!allowed.contains(connectionId)) {
                throw new SecurityException("Adaptive SQL connection is not authorized: " + connectionId);
            }
            return;
        }
        if (connectionRegistry != null) {
            try {
                connectionRegistry.get(connectionId);
            } catch (RuntimeException ex) {
                throw new SecurityException("Unknown or unregistered connection: " + connectionId, ex);
            }
        }
    }
}