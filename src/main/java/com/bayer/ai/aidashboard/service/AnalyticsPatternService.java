package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.QueryIntent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Locale;

@Service
@RequiredArgsConstructor
@Slf4j
public class AnalyticsPatternService {
    private final QueryIntentService queryIntentService;

    public String buildAnalyticsGuidance(String userPrompt) {
        String text = userPrompt == null ? "" : userPrompt.toLowerCase(Locale.ROOT);
        QueryIntent intent = queryIntentService.detect(userPrompt == null ? "" : userPrompt);
        StringBuilder result = new StringBuilder(buildBaseGuidance(intent));
        if (isRankingQuery(text)) result.append(buildRankingGuidance());
        if (isQuartileQuery(text)) result.append(buildQuartileGuidance());
        if (isPercentileQuery(text)) result.append(buildPercentileGuidance());
        if (isMultiMeasureQuery(text)) result.append(buildMultiMeasureGuidance());
        if (isConditionalComparisonQuery(text)) result.append(buildConditionalComparisonGuidance());
        result.append(buildGeneralSqlRules());
        return result.toString();
    }

    private String buildBaseGuidance(QueryIntent intent) {
        return switch (intent) {
            case KPI -> "KPI REQUEST: Return one aggregated result for the requested KPI.\n";
            case TOP_N -> """
                TOP N ANALYSIS: Aggregate by the requested dimension(s) first (no time bucket unless requested).
                Use DENSE_RANK() or RANK() in a CTE and filter rank <= N outside.
                For multiple metrics, rank each metric in its own CTE and combine with UNION ALL (metric_name, dimension_value, metric_value, rank_val).
                """;
            case TREND -> """
                TREND ANALYSIS: Aggregate by the requested time grain using DATE_TRUNC only when time/trend is asked.
                Sort chronologically. Do not add ranking windows unless requested.
                """;
            case COMPARISON -> "COMPARISON ANALYSIS: Return requested measures grouped by requested dimensions.\n";
            case CONTRIBUTION -> "CONTRIBUTION ANALYSIS: Use 100.0 * grouped_measure / NULLIF(SUM(grouped_measure) OVER (), 0).\n";
            case GROWTH -> "GROWTH ANALYSIS: Aggregate by period, then use LAG(value) OVER (ORDER BY period).\n";
            case PARETO -> "PARETO ANALYSIS: Aggregate by entity and compute cumulative SUM() OVER (ORDER BY value DESC).\n";
            case DISTRIBUTION -> "DISTRIBUTION ANALYSIS: Group by category and aggregate requested measure.\n";
            default -> "GENERAL ANALYSIS: Use minimum verified tables and joins.\n";
        };
    }

    private boolean isRankingQuery(String q) {
        return containsAny(q, "rank", "ranking", "quartile", "percentile", "top ");
    }

    private String buildRankingGuidance() {
        return "RANKING: Aggregate first, then use DENSE_RANK() or RANK() over ordered CTE.\n";
    }

    private boolean isQuartileQuery(String q) {
        return containsAny(q, "quartile", "top quarter", "bottom quarter", "top 25%", "bottom 25%");
    }

    private String buildQuartileGuidance() {
        return "QUARTILES: Use NTILE(4) OVER (ORDER BY measure DESC).\n";
    }

    private boolean isPercentileQuery(String q) {
        return containsAny(q, "percentile", "top 10%", "bottom 10%", "top 20%", "bottom 20%");
    }

    private String buildPercentileGuidance() {
        return "PERCENTILES: Use PERCENT_RANK/CUME_DIST or PERCENTILE_CONT/DISC as requested.\n";
    }

    private boolean isMultiMeasureQuery(String q) {
        return containsAny(q, " and ", " versus ", " vs ", " compared with ", " compared to ");
    }

    private String buildMultiMeasureGuidance() {
        return "MULTI-MEASURE: Aggregate independent fact sources separately before joining.\n";
    }

    private boolean isConditionalComparisonQuery(String q) {
        return containsAny(q, "flag", "flagging", "underperform", "opportunity", "but the bottom");
    }

    private String buildConditionalComparisonGuidance() {
        return "FLAGGING: Compute metrics/ranks in a CTE, flag in outer SELECT with CASE WHEN.\n";
    }

    private String buildGeneralSqlRules() {
        return "GLOBAL: Return one PostgreSQL SELECT only, no markdown.\n";
    }

    private boolean containsAny(String text, String... terms) {
        for (String term : terms) if (text.contains(term)) return true;
        return false;
    }
}