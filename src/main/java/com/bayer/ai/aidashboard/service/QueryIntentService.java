package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.QueryIntent;
import org.springframework.stereotype.Service;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class QueryIntentService {
    private static final Pattern RANKING = Pattern.compile(
            "(?i)\\b(rank|ranking|ranked|top\\s+\\d+|bottom\\s+\\d+|quartile|percentile|top\\s+half|bottom\\s+half)\\b");
    private static final Pattern GROWTH = Pattern.compile(
            "(?i)\\b(growth|growing|increase|decrease|declining|decline|growth rate)\\b");

    public QueryIntent detect(String prompt) {
        if (prompt == null || prompt.isBlank()) return QueryIntent.UNKNOWN;
        String p = prompt.toLowerCase(Locale.ROOT);
        if (isParetoQuery(p)) return QueryIntent.PARETO;
        // An explicit rank request must not fall through to DETAIL or COMPARISON.
        if (isTopNQuery(p)) return QueryIntent.TOP_N;
        if (isGrowthQuery(p)) return QueryIntent.GROWTH;
        if (isContributionQuery(p)) return QueryIntent.CONTRIBUTION;
        if (isTrendQuery(p)) return QueryIntent.TREND;
        if (isComparisonQuery(p)) return QueryIntent.COMPARISON;
        if (isDistributionQuery(p)) return QueryIntent.DISTRIBUTION;
        if (isKpiQuery(p)) return QueryIntent.KPI;
        return QueryIntent.DETAIL;
    }
    private boolean isTopNQuery(String p) {
        return RANKING.matcher(p).find() || containsAny(p,
                "top products", "top customers", "highest", "largest", "leading", "best performing");
    }
    private boolean isTrendQuery(String p) {
        return containsAny(p, "trend", "monthly", "quarterly", "weekly", "yearly",
                "over time", "timeline", "month wise", "daily", "historical");
    }
    private boolean isComparisonQuery(String p) {
        return containsAny(p, "compare", "comparison", "versus", " vs ", "against");
    }
    private boolean isContributionQuery(String p) {
        return containsAny(p, "share", "contribution", "percentage", "market share", "% contribution");
    }
    private boolean isGrowthQuery(String p) { return GROWTH.matcher(p).find(); }
    private boolean isParetoQuery(String p) {
        return containsAny(p, "pareto", "80%", "eighty percent", "80 20");
    }
    private boolean isDistributionQuery(String p) {
        return containsAny(p, "distribution", "breakdown", "composition", "split by", "segmentation");
    }
    private boolean isKpiQuery(String p) {
        return Pattern.compile("^(total|average|avg|count|sum|maximum|minimum|max|min)\\b")
                .matcher(p).find();
    }
    private boolean containsAny(String text, String... terms) {
        for (String term : terms) if (text.contains(term)) return true;
        return false;
    }
}
