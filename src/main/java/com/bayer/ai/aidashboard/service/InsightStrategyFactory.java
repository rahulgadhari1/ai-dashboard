package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.AnalyticsIntent;
import com.bayer.ai.aidashboard.strategy.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class InsightStrategyFactory {

    private final TrendInsightStrategy trend;

    private final ComparisonInsightStrategy comparison;

    private final ContributionInsightStrategy contribution;

    public InsightStrategy get(
            AnalyticsIntent intent) {

        return switch (intent) {

            case TREND ->
                    trend;

            case CONTRIBUTION ->
                    contribution;

            default ->
                    comparison;
        };
    }
}