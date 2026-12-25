package com.bayer.ai.aidashboard.adaptive;

import java.util.Optional;

/**
 * Optional, externalized metric registry (DB, YAML, or semantic catalog).
 * Random databases operate cleanly with NoopMetricRegistry when no domain
 * formulas are configured.
 */
public interface MetricRegistry {

    record MetricFormula(
            String canonicalTerm,
            String sqlGuidance,
            String description
    ) {}

    Optional<MetricFormula> find(String connectionId, String schemaFingerprint, String conceptText);

    default String promptGuidance(String connectionId, String schemaFingerprint, String question) {
        return "";
    }
}