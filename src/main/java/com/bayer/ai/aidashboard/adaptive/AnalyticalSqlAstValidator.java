package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generic structural and schema-grounded AST guard.
 * Validates temporal contracts, qualified/unqualified column references against SchemaSnapshot,
 * CTE alias scoping, join-key compatibility, and PostgreSQL date-interval operand safety.
 */
@Service
@Slf4j
public class AnalyticalSqlAstValidator {

    private static final Pattern TIME_BUCKET_CALL_PATTERN = Pattern.compile(
            "(?i)\\b(date_trunc|extract|date_part|strftime|to_char)\\s*\\("
    );

    private static final Pattern TEMPORAL_SQL_SIGNAL_PATTERN = Pattern.compile(
            "(?i)\\b(current_date|current_timestamp|now\\s*\\(\\)|interval\\s+'|"
                    + "dateadd\\s*\\(|datediff\\s*\\(|date_sub\\s*\\(|"
                    + "[a-z0-9_]*(?:date|time|timestamp|_at)\\b)"
    );

    private static final Pattern DATE_MINUS_INTERVAL_CMP_PATTERN = Pattern.compile(
            "(?i)(?:[a-z0-9_$.]+\\s*-\\s*current_date|current_date\\s*-\\s*[a-z0-9_$.]+)\\s*(?:<=|>=|<|>|=|!=|<>)\\s*interval\\s+'[^']+'"
                    + "|interval\\s+'[^']+'\\s*(?:<=|>=|<|>|=|!=|<>)\\s*(?:[a-z0-9_$.]+\\s*-\\s*current_date|current_date\\s*-\\s*[a-z0-9_$.]+)"
    );

    private static final Pattern QUALIFIED_REF_PATTERN = Pattern.compile(
            "(?i)\\b([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)\\b"
    );

    private static final Pattern CTE_BLOCK_PATTERN = Pattern.compile(
            "(?is)(?:with|,\\s*)([a-z_][a-z0-9_]*)\\s*(?:\\(([^)]*)\\))?\\s+as\\s*\\("
    );

    private static final Pattern FROM_OR_JOIN_ALIAS_PATTERN = Pattern.compile(
            "(?i)\\b(?:from|join)\\s+(?:([a-z_][a-z0-9_]*)\\.)?([a-z_][a-z0-9_]*)(?:\\s+(?:as\\s+)?([a-z_][a-z0-9_]*))?"
    );

    private static final Pattern JOIN_ON_PAIR_PATTERN = Pattern.compile(
            "(?i)\\b([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)\\s*=\\s*([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)"
    );

    private static final Pattern SELF_RATIO_PATTERN = Pattern.compile(
            "(?i)\\b([a-z0-9_$.]+)\\s*/\\s*nullif\\s*\\(\\s*\\1\\s*,"
    );

    private static final Set<String> SQL_KEYWORDS_OR_SCHEMAS = Set.of(
            "public", "information_schema", "pg_catalog", "dbo", "sys",
            "select", "from", "where", "join", "on", "and", "or", "as", "case", "when", "then", "else", "end"
    );

    private static final Pattern JOIN_PATTERN = Pattern.compile("(?i)\\bjoin\\b");
    private static final Pattern AGGREGATE_PATTERN = Pattern.compile("(?i)\\b(sum|count|avg|min|max)\\s*\\(");
    private static final Pattern WINDOW_RANK_PATTERN = Pattern.compile("(?i)\\b(rank|dense_rank|row_number)\\s*\\(");

    private static final Pattern RANK_FILTER_PATTERN = Pattern.compile(
            "(?is).*\\b(limit|fetch)\\b.*|.*\\b[a-z0-9_]*(?:rank|rnk|row_num)[a-z0-9_]*\\s*(<=|<|=)\\s*\\d+.*"
    );

    private final TemporalContractExtractor temporalContractExtractor;
    private final TemporalContractAdapter temporalContractAdapter;
    private final SchemaKnowledgeService schemaKnowledgeService;

    public AnalyticalSqlAstValidator() {
        this(new TemporalContractExtractor(), null);
    }

    public AnalyticalSqlAstValidator(TemporalContractExtractor temporalContractExtractor) {
        this(temporalContractExtractor, null);
    }

    @Autowired
    public AnalyticalSqlAstValidator(
            TemporalContractExtractor temporalContractExtractor,
            @Nullable SchemaKnowledgeService schemaKnowledgeService
    ) {
        this.temporalContractExtractor = temporalContractExtractor == null
                ? new TemporalContractExtractor() : temporalContractExtractor;
        this.temporalContractAdapter = new TemporalContractAdapter(this.temporalContractExtractor);
        this.schemaKnowledgeService = schemaKnowledgeService;
    }

    public void validate(ResolvedAnalyticalRequest plan, String sql) {
        AnalyticalTemporalContract contract = temporalContractAdapter.resolve(plan);
        validate(plan, contract, sql);
    }

    public void validate(ResolvedAnalyticalRequest plan, AnalyticalTemporalContract temporalContract, String sql) {
        validate(plan, temporalContract, null, sql);
    }

    public void validate(
            ResolvedAnalyticalRequest plan,
            AnalyticalTemporalContract temporalContract,
            @Nullable SchemaSnapshot snapshot,
            String sql
    ) {
        if (plan.needsClarification()) {
            throw new IllegalArgumentException(plan.clarificationQuestion());
        }
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL is required");
        }

        AnalyticalTemporalContract contract = temporalContract == null
                ? temporalContractAdapter.resolve(plan)
                : temporalContract;

        SchemaSnapshot effectiveSnapshot = snapshot != null ? snapshot : resolveSnapshotSafely(plan.connectionId());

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
            String fullSqlLower = stripCommentsAndLiterals(sql).toLowerCase(Locale.ROOT);
            String groupSql = primary.getGroupBy() == null ? "" : primary.getGroupBy().toString().toLowerCase(Locale.ROOT);
            String whereSql = primary.getWhere() == null ? "" : primary.getWhere().toString().toLowerCase(Locale.ROOT);
            String havingSql = primary.getHaving() == null ? "" : primary.getHaving().toString().toLowerCase(Locale.ROOT);
            String orderSql = formatOrderBy(primary.getOrderByElements());
            boolean hasSetOperation = select instanceof SetOperationList;
            boolean hasWindowRank = WINDOW_RANK_PATTERN.matcher(fullSqlLower).find();
            boolean hasTimeBucket = TIME_BUCKET_CALL_PATTERN.matcher(fullSqlLower).find();
            boolean hasTemporalSignal = hasTimeBucket || TEMPORAL_SQL_SIGNAL_PATTERN.matcher(fullSqlLower).find();
            boolean requiresTimeBucketing = contract.requiresTimeBucketing();
            boolean hasLookbackWindows = contract.hasLookbackWindows();

            boolean bucketInGroupOrSelect = TIME_BUCKET_CALL_PATTERN.matcher(groupSql).find()
                    || (primary.getSelectItems() != null && primary.getSelectItems().stream()
                    .anyMatch(item -> {
                        String s = item.toString().toLowerCase(Locale.ROOT);
                        return TIME_BUCKET_CALL_PATTERN.matcher(s).find() && !s.contains(" case ");
                    }));
            if (!requiresTimeBucketing && bucketInGroupOrSelect) {
                errors.add("Unrequested time bucketing (DATE_TRUNC/EXTRACT) when no time breakdown was requested");
            }

            if (DATE_MINUS_INTERVAL_CMP_PATTERN.matcher(fullSqlLower).find()) {
                errors.add("Invalid date-interval comparison (date minus date is integer days, not INTERVAL)");
            }

            if (SELF_RATIO_PATTERN.matcher(fullSqlLower).find()) {
                errors.add("Degenerate ratio detected (numerator equals denominator)");
            }

            if (effectiveSnapshot != null) {
                validateSchemaBindingsAndJoins(effectiveSnapshot, fullSqlLower, errors);
            }

            for (String term : plan.aggregationGrain()) {
                String column = dimensionColumn(plan, term);
                if (column != null && (containsIdentifier(groupSql, column) || containsIdentifier(fullSqlLower, column))) {
                    continue;
                }
                if (isTemporalTerm(term) && (hasTimeBucket || !requiresTimeBucketing)) {
                    continue;
                }
                if (containsIdentifier(fullSqlLower, norm(term).replace(' ', '_'))) {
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
                boolean requiresBucket = requiresTimeBucketing
                        && t.granularity() != null
                        && !"NONE".equalsIgnoreCase(t.granularity());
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
                    boolean satisfiedByWindowOrBucket = (!requiresBucket && syntheticTemporalTerm && hasTemporalSignal)
                            || (hasLookbackWindows && hasTemporalSignal);
                    if (!satisfiedByWindowOrBucket) {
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

    private void validateSchemaBindingsAndJoins(SchemaSnapshot snapshot, String sqlLower, List<String> errors) {
        if (snapshot.tables() == null || snapshot.tables().isEmpty()) {
            return;
        }

        Map<String, Set<String>> tableColumns = new HashMap<>();
        for (var t : snapshot.tables()) {
            if (t.name() == null) continue;
            Set<String> cols = new HashSet<>();
            if (t.columns() != null) {
                for (var c : t.columns()) {
                    if (c.name() != null) cols.add(c.name().toLowerCase(Locale.ROOT));
                }
            }
            tableColumns.put(t.name().toLowerCase(Locale.ROOT), cols);
        }

        Map<String, Set<String>> cteOutputColumns = new LinkedHashMap<>();
        Matcher cteMatcher = CTE_BLOCK_PATTERN.matcher(sqlLower);
        while (cteMatcher.find()) {
            String cteName = cteMatcher.group(1).toLowerCase(Locale.ROOT);
            Set<String> explicitCols = new LinkedHashSet<>();
            if (cteMatcher.group(2) != null && !cteMatcher.group(2).isBlank()) {
                for (String part : cteMatcher.group(2).split(",")) {
                    String col = part.trim().toLowerCase(Locale.ROOT);
                    if (!col.isBlank()) explicitCols.add(col);
                }
            }
            cteOutputColumns.put(cteName, explicitCols);
        }

        Map<String, String> aliasToSource = new HashMap<>();
        Matcher aliasMatcher = FROM_OR_JOIN_ALIAS_PATTERN.matcher(sqlLower);
        while (aliasMatcher.find()) {
            String tableOrCte = aliasMatcher.group(2).toLowerCase(Locale.ROOT);
            String alias = aliasMatcher.group(3) == null ? tableOrCte : aliasMatcher.group(3).toLowerCase(Locale.ROOT);
            if (!SQL_KEYWORDS_OR_SCHEMAS.contains(tableOrCte)) {
                aliasToSource.put(alias, tableOrCte);
                aliasToSource.putIfAbsent(tableOrCte, tableOrCte);
            }
        }

        Matcher refMatcher = QUALIFIED_REF_PATTERN.matcher(sqlLower);
        while (refMatcher.find()) {
            String qualifier = refMatcher.group(1).toLowerCase(Locale.ROOT);
            String col = refMatcher.group(2).toLowerCase(Locale.ROOT);
            if (SQL_KEYWORDS_OR_SCHEMAS.contains(qualifier)) {
                continue;
            }
            String resolvedSource = aliasToSource.getOrDefault(qualifier, qualifier);
            if (tableColumns.containsKey(resolvedSource)) {
                if (!tableColumns.get(resolvedSource).contains(col)) {
                    errors.add("Unknown column reference " + qualifier + "." + col + " (table " + resolvedSource + ")");
                }
            } else if (cteOutputColumns.containsKey(resolvedSource)) {
                Set<String> cteCols = cteOutputColumns.get(resolvedSource);
                if (!cteCols.isEmpty() && !cteCols.contains(col)) {
                    errors.add("Unknown CTE column reference " + qualifier + "." + col);
                }
            }
        }

        if (snapshot.foreignKeys() != null && !snapshot.foreignKeys().isEmpty()) {
            Set<String> allowedPairs = new HashSet<>();
            for (var fk : snapshot.foreignKeys()) {
                if (fk.sourceTable() == null || fk.targetTable() == null) continue;
                String sT = fk.sourceTable().toLowerCase(Locale.ROOT);
                String tT = fk.targetTable().toLowerCase(Locale.ROOT);
                String sC = fk.sourceColumn() == null ? "" : fk.sourceColumn().toLowerCase(Locale.ROOT);
                String tC = fk.targetColumn() == null ? "" : fk.targetColumn().toLowerCase(Locale.ROOT);
                allowedPairs.add(sT + "." + sC + "=" + tT + "." + tC);
                allowedPairs.add(tT + "." + tC + "=" + sT + "." + sC);
            }

            Matcher joinOnMatcher = JOIN_ON_PAIR_PATTERN.matcher(sqlLower);
            while (joinOnMatcher.find()) {
                String lAlias = joinOnMatcher.group(1).toLowerCase(Locale.ROOT);
                String lCol = joinOnMatcher.group(2).toLowerCase(Locale.ROOT);
                String rAlias = joinOnMatcher.group(3).toLowerCase(Locale.ROOT);
                String rCol = joinOnMatcher.group(4).toLowerCase(Locale.ROOT);

                String lSrc = aliasToSource.get(lAlias);
                String rSrc = aliasToSource.get(rAlias);
                if (lSrc == null || rSrc == null || !tableColumns.containsKey(lSrc) || !tableColumns.containsKey(rSrc)) {
                    continue;
                }
                if (lSrc.equals(rSrc)) {
                    continue;
                }
                String fwd = lSrc + "." + lCol + "=" + rSrc + "." + rCol;
                String rev = rSrc + "." + rCol + "=" + lSrc + "." + lCol;
                boolean sameKeyName = lCol.equals(rCol) && lCol.endsWith("_id");
                if (!allowedPairs.contains(fwd) && !allowedPairs.contains(rev) && !sameKeyName) {
                    errors.add("Unverified join predicate: " + lAlias + "." + lCol + " = " + rAlias + "." + rCol);
                }
            }
        }
    }

    private String stripCommentsAndLiterals(String sql) {
        return sql.replaceAll("--[^\\n]*|/\\*[\\s\\S]*?\\*/", " ")
                .replaceAll("'[^']*'", "''");
    }

    private SchemaSnapshot resolveSnapshotSafely(String connectionId) {
        if (schemaKnowledgeService == null || connectionId == null) {
            return null;
        }
        try {
            return schemaKnowledgeService.current(connectionId);
        } catch (RuntimeException ex) {
            return null;
        }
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