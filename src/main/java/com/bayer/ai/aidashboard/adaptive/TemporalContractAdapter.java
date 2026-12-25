package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Bridges TemporalContractExtractor and ResolvedAnalyticalRequest into the
 * decoupled AnalyticalTemporalContract without mutating domain-specific logic.
 */
@Component
public class TemporalContractAdapter {

    private final TemporalContractExtractor extractor;

    public TemporalContractAdapter(TemporalContractExtractor extractor) {
        this.extractor = extractor == null ? new TemporalContractExtractor() : extractor;
    }

    public AnalyticalTemporalContract resolve(ResolvedAnalyticalRequest request) {
        TemporalContract extracted = request == null
                ? TemporalContract.empty()
                : extractor.extract(request.originalQuestion());

        Set<String> seenBuckets = new LinkedHashSet<>();
        List<AnalyticalTemporalContract.TimeBucket> buckets = new ArrayList<>();

        if (request != null && request.timeRequirements() != null) {
            for (var tr : request.timeRequirements()) {
                String gran = tr.granularity() == null ? "NONE" : tr.granularity().toUpperCase(Locale.ROOT);
                if (!"NONE".equals(gran) && seenBuckets.add(gran)) {
                    buckets.add(new AnalyticalTemporalContract.TimeBucket(gran, tr.dimensionTerm()));
                }
            }
        }
        for (String bucket : extracted.buckets()) {
            String norm = bucket.toUpperCase(Locale.ROOT);
            if (seenBuckets.add(norm)) {
                buckets.add(new AnalyticalTemporalContract.TimeBucket(norm, "time"));
            }
        }

        String preferredTemporalCol = pickTemporalColumnHint(request);
        List<AnalyticalTemporalContract.LookbackWindow> windows = new ArrayList<>();
        for (var w : extracted.windows()) {
            windows.add(new AnalyticalTemporalContract.LookbackWindow(
                    w.direction(), w.amount(), w.unit(), preferredTemporalCol
            ));
        }

        return new AnalyticalTemporalContract(buckets, windows);
    }

    private String pickTemporalColumnHint(ResolvedAnalyticalRequest request) {
        if (request == null || request.dimensions() == null) {
            return "";
        }
        for (var b : request.dimensions()) {
            String type = b.jdbcType() == null ? "" : b.jdbcType().toUpperCase(Locale.ROOT);
            if ("TIME".equalsIgnoreCase(b.role()) || type.contains("DATE") || type.contains("TIME")) {
                return b.column() == null ? "" : b.column();
            }
        }
        return "";
    }
}