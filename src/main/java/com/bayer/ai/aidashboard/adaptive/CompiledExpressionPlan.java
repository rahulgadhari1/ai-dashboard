package com.bayer.ai.aidashboard.adaptive;

import java.util.Map;
import java.util.Objects;

/** Immutable, schema-version-scoped, verified expression fragments. */
public record CompiledExpressionPlan(String connectionId, String schemaFingerprint,
                                     Map<String, String> sqlByTerm) {
    public CompiledExpressionPlan {
        Objects.requireNonNull(connectionId);
        Objects.requireNonNull(schemaFingerprint);
        sqlByTerm = Map.copyOf(sqlByTerm);
    }
    public static CompiledExpressionPlan empty(ResolvedAnalyticalRequest request) {
        return new CompiledExpressionPlan(request.connectionId(), request.schemaFingerprint(), Map.of());
    }
}
