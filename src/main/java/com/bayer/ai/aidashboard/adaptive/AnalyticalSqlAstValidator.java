package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generic AST guard that verifies required analytical clauses without rejecting
 * valid CTE, window-ranking, or UNION ALL shapes, while catching unrequested time bucketing.
 */
@Service
@Slf4j
public class AnalyticalSqlAstValidator {

    private static final Pattern TIME_BUCKET_CALL_PATTERN = Pattern.compile(
            "(?i)\\b(date_trunc|extract|date_part|strftime|to_char)\\s*\\("
    );

    private static final Pattern TEMPORAL_SQL_SIGNAL_PATTERN = Pattern.compile(
            "(?i)\\b(current_date|current_timestamp|now\\s*\\(\\)|interval\\s+'|"
                    + "[a-z0-9_]*(?:date|time|timestamp|expiry|expiration|_at)\\b)"
    );

    private static final Pattern JOIN_PATTERN = Pattern.compile("(?i)\\bjoin\\b");
    private static final Pattern AGGREGATE_PATTERN = Pattern.compile("(?i)\\b(sum|count|avg|min|max)\\s*\\(");
    private static final Pattern WINDOW_RANK_PATTERN = Pattern.compile("(?i)\\b(rank|dense_rank|row_number)\\s*\\(");

    private static final Pattern RANK_FILTER_PATTERN = Pattern.compile(
            "(?is).*\\b(limit|fetch)\\b.*|.*\\b[a-z0-9_]*(?:rank|rnk|row_num)[a-z0-9_]*\\s*(<=|<|=)\\s*\\d+.*"
    );

    private static final Pattern EXPLICIT_TIME_REQUEST_PATTERN = Pattern.compile(
            "(?i)\\b(by\\s+(day|daily|week|weekly|month|monthly|quarter|quarterly|year|yearly)|"
                    + "over\\s+time|time\\s+series|trend|trends|per\\s+(day|week|month|quarter|year))\\b"
    );

    public void validate(ResolvedAnalyticalRequest plan, String sql) {
        if (plan.needsClarification()) {
            throw new IllegalArgumentException(plan.clarificationQuestion());
        }
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL is required");
        }

        log.debug("Validating SQL AST for connection={}, sql={}", plan.connectionId(), sql);

        try {
            var statement = CCJSqlParserUtil.parse(sql);
            if (!(statement instanceof Select select)) {
                throw new IllegalArgumentException("SELECT required");
            }

            PlainSelect primary = extractPrimaryPlainSelect(select);
            if (primary == null) {
                throw new IllegalArgumentException("Unsupported outer query shape");
            }

            List<String> errors = new ArrayList<>();
            String fullSqlLower = sql.toLowerCase(Locale.ROOT);
            String groupSql = primary.getGroupBy() == null ? "" : primary.getGroupBy().toString().toLowerCase(Locale.ROOT);
            String whereSql = primary.getWhere() == null ? "" : primary.getWhere().toString().toLowerCase(Locale.ROOT);
            String havingSql = primary.getHaving() == null ? "" : primary.getHaving().toString().toLowerCase(Locale.ROOT);
            String orderSql = formatOrderBy(primary.getOrderByElements());
            boolean hasSetOperation = select instanceof SetOperationList;
            boolean hasWindowRank = WINDOW_RANK_PATTERN.matcher(fullSqlLower).find();
            boolean hasTimeBucket = TIME_BUCKET_CALL_PATTERN.matcher(fullSqlLower).find();
            boolean hasTemporalSignal = hasTimeBucket || TEMPORAL_SQL_SIGNAL_PATTERN.matcher(fullSqlLower).find();

            if (plan.timeRequirements().isEmpty() && hasTimeBucket && !asksForTimeBreakdown(plan.originalQuestion())) {
                errors.add("Unrequested time bucketing (DATE_TRUNC/EXTRACT) when no time breakdown was requested");
            }

            for (String term : plan.aggregationGrain()) {
                String column = dimensionColumn(plan, term);
                if (column != null && (containsIdentifier(groupSql, column) || containsIdentifier(fullSqlLower, column))) {
                    continue;
                }
                if (isTemporalTerm(term) && hasTimeBucket) {
                    continue;
                }
                errors.add("Missing grouping concept: " + term);
            }

            for (var f : plan.filters()) {
                String column = dimensionColumn(plan, f.dimensionTerm());
                boolean presentInFilterClause = column != null
                        && (containsIdentifier(whereSql, column)
                        || containsIdentifier(havingSql, column)
                        || containsIdentifier(fullSqlLower, column));
                if (!presentInFilterClause) {
                    errors.add("Missing filter dimension: " + f.dimensionTerm());
                }
            }

            for (var t : plan.timeRequirements()) {
                String column = dimensionColumn(plan, t.dimensionTerm());
                boolean requiresBucket = t.granularity() != null && !"NONE".equalsIgnoreCase(t.granularity());
                boolean hasGranularityBucket = requiresBucket && hasTimeBucket;
                boolean syntheticTemporalTerm = isTemporalTerm(t.dimensionTerm());

                if (column != null) {
                    if (!containsIdentifier(fullSqlLower, column) && !hasGranularityBucket && !hasTemporalSignal) {
                        errors.add("Missing time dimension: " + t.dimensionTerm());
                    }
                    if (requiresBucket && !hasGranularityBucket && !containsIdentifier(groupSql, column)) {
                        errors.add("Missing time bucketing for: " + t.dimensionTerm());
                    }
                } else if (!hasGranularityBucket) {
                    boolean satisfiedByLookback = !requiresBucket && syntheticTemporalTerm && hasTemporalSignal;
                    if (!satisfiedByLookback) {
                        errors.add("Missing time dimension: " + t.dimensionTerm());
                    }
                    if (requiresBucket) {
                        errors.add("Missing time bucketing for: " + t.dimensionTerm());
                    }
                }

                if (t.startInclusive() != null || t.endExclusive() != null) {
                    if (whereSql.isBlank() && !fullSqlLower.contains(" where ")) {
                        errors.add("Missing time filter predicate for: " + t.dimensionTerm());
                    }
                }
            }

            for (var ranking : plan.rankings()) {
                boolean hasWindowOrOrder = hasWindowRank || !orderSql.isBlank() || hasSetOperation;
                if (!hasWindowOrOrder) {
                    errors.add("Missing ranking: " + ranking.measureTerm());
                }
                if (!ranking.partitionTerms().isEmpty()
                        && fullSqlLower.contains("over (")
                        && !fullSqlLower.contains("partition by")) {
                    errors.add("Missing ranking partition: " + ranking.measureTerm());
                }
                if (ranking.topN() != null) {
                    boolean hasLimitOrRankFilter = RANK_FILTER_PATTERN.matcher(fullSqlLower).matches()
                            || primary.getLimit() != null
                            || primary.getFetch() != null
                            || hasSetOperation;
                    if (!hasLimitOrRankFilter) {
                        errors.add("Missing top-N limit for ranking: " + ranking.measureTerm());
                    }
                }
            }

            for (var sort : plan.sorting()) {
                if (orderSql.isBlank() && !hasSetOperation) {
                    errors.add("Missing ORDER BY: " + sort.conceptTerm());
                }
            }

            int joinCount = countMatches(JOIN_PATTERN, fullSqlLower);
            boolean hasAggregate = AGGREGATE_PATTERN.matcher(fullSqlLower).find();
            boolean hasPreAggregation = fullSqlLower.contains("with ")
                    || fullSqlLower.matches("(?s).*\\bfrom\\s*\\(\\s*select\\b.*")
                    || fullSqlLower.matches("(?s).*\\bjoin\\s*\\(\\s*select\\b.*");
            if (joinCount >= 2 && hasAggregate && !hasPreAggregation) {
                errors.add("Rewrite using WITH CTEs or subqueries to aggregate each source at its compatible grain before joining multiple tables");
            }

            if (!errors.isEmpty()) {
                String joined = String.join("; ", errors);
                log.warn("Analytical AST validation failed for connection={}: {} | sql={}", plan.connectionId(), joined, sql);
                throw new IllegalArgumentException(joined);
            }
        } catch (net.sf.jsqlparser.JSQLParserException e) {
            log.warn("SQL AST parsing failed for connection={}: {} | sql={}", plan.connectionId(), e.getMessage(), sql);
            throw new IllegalArgumentException("SQL AST parsing failed: " + e.getMessage(), e);
        }
    }

    private boolean asksForTimeBreakdown(String question) {
        return question != null && EXPLICIT_TIME_REQUEST_PATTERN.matcher(question).find();
    }

    private int countMatches(Pattern pattern, String text) {
        if (text == null || text.isEmpty()) return 0;
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) count++;
        return count;
    }

    private PlainSelect extractPrimaryPlainSelect(Select select) {
        if (select instanceof PlainSelect ps) return ps;
        if (select instanceof SetOperationList setOp && setOp.getSelects() != null) {
            for (var body : setOp.getSelects()) {
                if (body instanceof PlainSelect ps) return ps;
            }
        }
        return null;
    }

    private String formatOrderBy(List<OrderByElement> elements) {
        if (elements == null || elements.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (OrderByElement el : elements) {
            if (!sb.isEmpty()) sb.append(", ");
            Expression expr = el.getExpression();
            if (expr != null) sb.append(expr.toString().toLowerCase(Locale.ROOT));
            if (!el.isAsc()) sb.append(" desc");
        }
        return sb.toString();
    }

    private String dimensionColumn(ResolvedAnalyticalRequest plan, String term) {
        String target = norm(term);
        for (var mapping : plan.dimensions()) {
            if (norm(mapping.businessTerm()).equals(target)) return mapping.column();
        }
        return null;
    }

    private boolean isTemporalTerm(String term) {
        String n = norm(term);
        return n.equals("time") || n.equals("date") || n.equals("month") || n.equals("monthly")
                || n.equals("year") || n.equals("yearly") || n.equals("quarter") || n.equals("quarterly")
                || n.equals("week") || n.equals("weekly") || n.equals("day") || n.equals("daily");
    }

    private boolean containsIdentifier(String sql, String identifier) {
        if (sql == null || sql.isBlank() || identifier == null || identifier.isBlank()) return false;
        return Pattern.compile("(?s).*\\b" + Pattern.quote(identifier.toLowerCase(Locale.ROOT)) + "\\b.*")
                .matcher(sql).matches();
    }

    private String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }
}