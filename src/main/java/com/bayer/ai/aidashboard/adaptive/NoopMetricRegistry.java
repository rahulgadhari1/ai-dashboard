package com.bayer.ai.aidashboard.adaptive;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
@ConditionalOnMissingBean(MetricRegistry.class)
public class NoopMetricRegistry implements MetricRegistry {

    @Override
    public Optional<MetricFormula> find(String connectionId, String schemaFingerprint, String conceptText) {
        return Optional.empty();
    }
}