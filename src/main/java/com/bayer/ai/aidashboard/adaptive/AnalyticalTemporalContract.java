package com.bayer.ai.aidashboard.adaptive;

import java.util.List;
import java.util.Locale;

/**
 * Explicit separation between grouped time-series buckets (e.g. DATE_TRUNC / GROUP BY)
 * and rolling/horizon lookback windows (e.g. WHERE col >= CURRENT_DATE - INTERVAL '30 days').
 */
public record AnalyticalTemporalContract(
        List<TimeBucket> timeBuckets,
        List<LookbackWindow> lookbackWindows
) {
    public AnalyticalTemporalContract {
        timeBuckets = timeBuckets == null ? List.of() : List.copyOf(timeBuckets);
        lookbackWindows = lookbackWindows == null ? List.of() : List.copyOf(lookbackWindows);
    }

    public record TimeBucket(String granularity, String dimensionHint) {
        public TimeBucket {
            granularity = granularity == null ? "NONE" : granularity.trim().toUpperCase(Locale.ROOT);
            dimensionHint = dimensionHint == null ? "" : dimensionHint.trim();
        }
    }

    public record LookbackWindow(String direction, int amount, String unit, String columnHint) {
        public LookbackWindow {
            direction = direction == null ? "WINDOW" : direction.trim().toUpperCase(Locale.ROOT);
            unit = unit == null ? "DAYS" : unit.trim().toUpperCase(Locale.ROOT);
            columnHint = columnHint == null ? "" : columnHint.trim();
        }
    }

    public boolean requiresTimeBucketing() {
        return timeBuckets.stream().anyMatch(b -> !"NONE".equals(b.granularity()));
    }

    public boolean hasLookbackWindows() {
        return !lookbackWindows.isEmpty();
    }

    public static AnalyticalTemporalContract empty() {
        return new AnalyticalTemporalContract(List.of(), List.of());
    }
}