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

/** AST guard that verifies required analytical clauses without rejecting supported shapes. */
@Service
@Slf4j
public class AnalyticalSqlAstValidator {

    private static final Pattern TIME_BUCKET_PATTERN = Pattern.compile(
            "(?is).*\\b(date_trunc|extract|date_part|strftime|to_char)\\s*\\(.*"
    );

    private static final Pattern JOIN_PATTERN = Pattern.compile(
            "(?i)\\bjoin\\b"
    );

    private static final Pattern AGGREGATE_PATTERN = Pattern.compile(
            "(?i)\\b(sum|count|avg|min|max)\\s*\\("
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
            String groupSql = primary.getGroupBy() == null
                    ? "" : primary.getGroupBy().toString().toLowerCase(Locale.ROOT);
            String whereSql = primary.getWhere() == null
                    ? "" : primary.getWhere().toString().toLowerCase(Locale.ROOT);
            String havingSql = primary.getHaving() == null
                    ? "" : primary.getHaving().toString().toLowerCase(Locale.ROOT);
            String orderSql = formatOrderBy(primary.getOrderByElements());

            for (String term : plan.aggregationGrain()) {
                String column = dimensionColumn(plan, term);
                if (column != null && (containsIdentifier(groupSql, column) || containsIdentifier(fullSqlLower, column))) {
                    continue;
                }
                if (isTemporalTerm(term) && TIME_BUCKET_PATTERN.matcher(fullSqlLower).matches()) {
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
                boolean hasGranularityBucket = t.granularity() != null
                        && !"NONE".equalsIgnoreCase(t.granularity())
                        && TIME_BUCKET_PATTERN.matcher(fullSqlLower).matches();

                if (column != null) {
                    if (!containsIdentifier(fullSqlLower, column) && !hasGranularityBucket) {
                        errors.add("Missing time dimension: " + t.dimensionTerm());
                    }
                    if (t.granularity() != null && !"NONE".equalsIgnoreCase(t.granularity())) {
                        if (!hasGranularityBucket && !containsIdentifier(groupSql, column)) {
                            errors.add("Missing time bucketing for: " + t.dimensionTerm());
                        }
                    }
                } else if (!hasGranularityBucket) {
                    errors.add("Missing time dimension: " + t.dimensionTerm());
                    if (t.granularity() != null && !"NONE".equalsIgnoreCase(t.granularity())) {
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
                boolean hasWindowOrOrder = fullSqlLower.contains("rank(")
                        || fullSqlLower.contains("dense_rank(")
                        || fullSqlLower.contains("row_number(")
                        || !orderSql.isBlank();
                if (!hasWindowOrOrder) {
                    errors.add("Missing ranking: " + ranking.measureTerm());
                }
                if (!ranking.partitionTerms().isEmpty() && !fullSqlLower.contains("partition by")) {
                    errors.add("Missing ranking partition: " + ranking.measureTerm());
                }
                if (ranking.topN() != null) {
                    boolean hasLimitOrFetch = fullSqlLower.matches("(?s).*\\b(limit|fetch)\\b.*")
                            || primary.getLimit() != null
                            || primary.getFetch() != null;
                    if (!hasLimitOrFetch) {
                        errors.add("Missing top-N limit for ranking: " + ranking.measureTerm());
                    }
                }
            }

            for (var sort : plan.sorting()) {
                if (orderSql.isBlank()) {
                    errors.add("Missing ORDER BY: " + sort.conceptTerm());
                }
            }

            // Generic multi-join aggregate guard: require pre-aggregation (CTE or derived table)
            // when joining across multiple sources with aggregates so any schema is supported.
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
                log.warn("Analytical AST validation failed for connection={}: {} | sql={}",
                        plan.connectionId(), joined, sql);
                throw new IllegalArgumentException(joined);
            }

            log.debug("Analytical AST validation succeeded for connection={}", plan.connectionId());
        } catch (net.sf.jsqlparser.JSQLParserException e) {
            log.warn("SQL AST parsing failed for connection={}: {} | sql={}",
                    plan.connectionId(), e.getMessage(), sql);
            throw new IllegalArgumentException("SQL AST parsing failed: " + e.getMessage(), e);
        }
    }

    private int countMatches(Pattern pattern, String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private PlainSelect extractPrimaryPlainSelect(Select select) {
        if (select instanceof PlainSelect ps) {
            return ps;
        }
        if (select instanceof SetOperationList setOp && setOp.getSelects() != null) {
            for (var body : setOp.getSelects()) {
                if (body instanceof PlainSelect ps) {
                    return ps;
                }
            }
        }
        return null;
    }

    private String formatOrderBy(List<OrderByElement> elements) {
        if (elements == null || elements.isEmpty()) {
            return "";
        }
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
            if (norm(mapping.businessTerm()).equals(target)) {
                return mapping.column();
            }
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
        if (sql == null || sql.isBlank() || identifier == null || identifier.isBlank()) {
            return false;
        }
        return Pattern.compile("(?s).*\\b" + Pattern.quote(identifier.toLowerCase(Locale.ROOT)) + "\\b.*")
                .matcher(sql).matches();
    }

    private String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }
}