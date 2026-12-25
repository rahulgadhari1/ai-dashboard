package com.bayer.ai.aidashboard.adaptive;

import java.util.List;

/**
 * Canonical temporal intent split:
 * - buckets: requested time-series grouping granularities (e.g., DAY, WEEK, MONTH, QUARTER, YEAR)
 * - windows: rolling/horizon predicates (e.g., "last 30 days", "under 90 days") that do NOT require GROUP BY
 */
public record TemporalContract(
        List<String> buckets,
        List<WindowFilter> windows
) {
    public TemporalContract {
        buckets = buckets == null ? List.of() : List.copyOf(buckets);
        windows = windows == null ? List.of() : List.copyOf(windows);
    }

    public record WindowFilter(String direction, int amount, String unit) {}

    public boolean requiresTimeBucketing() {
        return !buckets.isEmpty();
    }

    public boolean hasLookbackWindow() {
        return !windows.isEmpty();
    }

    public static TemporalContract empty() {
        return new TemporalContract(List.of(), List.of());
    }
}