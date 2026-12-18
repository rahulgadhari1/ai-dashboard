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
        log.debug("Analytics guidance generated for intent={}", intent);
        return result.toString();
    }

    private String buildBaseGuidance(QueryIntent intent) {
        return switch (intent) {
            case KPI -> """
                KPI REQUEST: Return one aggregated result for a single overall KPI.
                Use COUNT, SUM or AVG when appropriate. Never SUM identifiers or ratios.
                """;
            case TOP_N -> """
                TOP N ANALYSIS: Rank requested entities by the requested measure.
                Apply LIMIT only when a row count is explicitly requested.
                For grouped rankings, use PARTITION BY. Preserve all entities when flagging.
                """;
            case TREND -> """
                TREND ANALYSIS:
                - Aggregate by the requested time grain using DATE_TRUNC where appropriate.
                - If comparing categories over time, GROUP BY both the time bucket and category.
                - Return one row per (time bucket, category) and the requested measure.
                - Sort chronologically. Do not collapse all categories into one total.
                - Do not add NTILE, RANK, percentile, or quartile columns unless explicitly requested.
                - For a simple trend, use no ranking windows.
                """;
            case COMPARISON -> """
                COMPARISON ANALYSIS: Return the requested measures grouped by the requested dimensions.
                Preserve separate categories and align all measures at compatible grain.
                """;
            case CONTRIBUTION -> """
                CONTRIBUTION ANALYSIS: Aggregate by the requested dimension first.
                Compute each group's percentage share against the grand total across all groups using:
                100.0 * grouped_measure / NULLIF(SUM(grouped_measure) OVER (), 0).
                NEVER divide a grouped aggregate by the same grouped aggregate (grouped_measure / grouped_measure always equals 100% per row).
                Use only metadata-supported identifiers and projected aliases.
                """;
            case GROWTH -> """
                GROWTH ANALYSIS: Aggregate by period, then use LAG(value) OVER (ORDER BY period).
                Calculate (current - previous) / NULLIF(previous,0).
                Do not nest window functions inside aggregate functions.
                """;
            case PARETO -> """
                PARETO ANALYSIS: Aggregate by entity and sort by descending contribution.
                Calculate cumulative contribution with SUM(value) OVER (ORDER BY value DESC).
                Apply the requested cumulative threshold, normally 80% when specified.
                """;
            case DISTRIBUTION -> """
                DISTRIBUTION ANALYSIS: Group by category, count or aggregate the requested measure,
                and return percentages only if requested.
                """;
            default -> "GENERAL ANALYSIS: Use the minimum required tables and metadata-supported joins.";
        };
    }

    private boolean isRankingQuery(String q) {
        return containsAny(q, "rank", "ranking", "quartile", "percentile", "top half", "bottom half");
    }
    private String buildRankingGuidance() {
        return """
            RANKING: Aggregate first, then calculate rankings separately for each requested measure.
            Use PARTITION BY for rankings within groups. Use DENSE_RANK for tied ranks.
            Use NTILE only when quartiles, halves or other ranked buckets are requested.
            For plain rankings use DENSE_RANK or RANK, not NTILE.
            Preserve all entities when flagging.
            Never substitute metric / MAX(metric) for population rank.
            """;
    }
    private boolean isQuartileQuery(String q) {
        return containsAny(q, "quartile", "top quarter", "bottom quarter", "top 25%", "bottom 25%");
    }
    private String buildQuartileGuidance() {
        return """
            QUARTILES: For ranked population quartiles, use NTILE(4) OVER
            (PARTITION BY requested_dimension ORDER BY requested_measure DESC, stable_key).
            Bucket 1 is highest when sorted DESC. Never use fractions of MAX.
            Statistical value quartiles may instead use PERCENTILE_CONT/DISC when explicitly requested.
            """;
    }
    private boolean isPercentileQuery(String q) {
        return containsAny(q, "percentile", "top 10%", "bottom 10%", "top 20%", "bottom 20%");
    }
    private String buildPercentileGuidance() {
        return """
            PERCENTILES: Distinguish percentile rank, percentile value threshold and top-N-percent population.
            Use PERCENT_RANK/CUME_DIST for ranking semantics and PERCENTILE_CONT/DISC for value thresholds.
            Do not divide a measure by its maximum to estimate percentile rank.
            """;
    }
    private boolean isMultiMeasureQuery(String q) {
        return containsAny(q, " and ", " versus ", " vs ", " compared with ", " compared to ");
    }
    private String buildMultiMeasureGuidance() {
        return """
            MULTI-MEASURE: Aggregate independent fact sources separately before joining.
            Align measures to the requested entity/time grain, avoiding fact-to-fact multiplication.
            Use LEFT JOIN when preserving all base entities is required.
            """;
    }
    private boolean isConditionalComparisonQuery(String q) {
        return containsAny(q, "flag", "flagging", "underperform", "opportunity", "but the bottom");
    }
    private String buildConditionalComparisonGuidance() {
        return """
            FLAGGING: Calculate measures and ranked groups in separate query layers.
            Return CASE WHEN conditions THEN TRUE ELSE FALSE END in the outer SELECT.
            Do not filter the population when the request is to flag all entities.
            """;
    }
    private String buildGeneralSqlRules() {
        return """
            GLOBAL: Generate one PostgreSQL SELECT statement. Use metadata-supported tables and joins.
            Resolve aliases within scope; use only projected CTE columns.
            Avoid unnecessary joins, metrics and ranking functions.
            Return executable SQL only, without markdown or explanations.
            """;
    }
    private boolean containsAny(String text, String... terms) {
        if (text == null) return false;
        for (String term : terms) if (text.contains(term)) return true;
        return false;
    }
}
