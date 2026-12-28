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
 */
@Service
@Slf4j
public class AnalyticalSqlAstValidator {

    private static final Pattern TIME_BUCKET_CALL_PATTERN = Pattern.compile(
            "(?i)\\b(date_trunc|extract|date_part|strftime|to_char)\\s*\\("
    );

    private static final Pattern EXTRACT_PERIOD_CALL_PATTERN = Pattern.compile(
            "(?i)\\bextract\\s*\\(\\s*(?:year|quarter|month|week|day)\\s+from\\b"
    );

    private static final Pattern SEASONALITY_INTENT_PATTERN = Pattern.compile(
            "(?i)\\b(seasonality|seasonal|month[- ]of[- ]year|day[- ]of[- ]week)\\b"
    );

    private static final Pattern TREND_INTENT_PATTERN = Pattern.compile(
            "(?i)\\b(trend|trends|over\\s+time|time[- ]series|monthly|weekly|daily|quarterly|yearly)\\b"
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

    private static final Pattern SCALAR_SUBQUERY_IN_PREDICATE = Pattern.compile(
            "(?is)\\b(?:=|!=|<>|<=|>=|<|>|between)\\s*\\(\\s*select\\b"
    );

    private static final Pattern QUALIFIED_REF_PATTERN = Pattern.compile(
            "(?i)\\b([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)\\b"
    );

    private static final Pattern CTE_BLOCK_PATTERN = Pattern.compile(
            "(?is)(?:with|,\\s*)([a-z_][a-z0-9_]*)\\s*(?:\\(([^)]*)\\))?\\s+as\\s*\\("
    );

    private static final Pattern TOP_LEVEL_SELECT_ALIAS_PATTERN = Pattern.compile(
            "(?is)(?:,|\\b[a-z_][a-z0-9_]*\\.[a-z_][a-z0-9_]*|\\))\\s+as\\s+([a-z_][a-z0-9_]*)\\b"
    );

    private static final Pattern FROM_OR_JOIN_ALIAS_PATTERN = Pattern.compile(
            "(?i)\\b(?:from|join)\\s+(?:([a-z_][a-z0-9_]*)\\.)?([a-z_][a-z0-9_]*)(?:\\s+(?:as\\s+)?([a-z_][a-z0-9_]*))?"
    );

    private static final Pattern DERIVED_TABLE_ALIAS_PATTERN = Pattern.compile(
            "(?i)\\)\\s+(?:as\\s+)?([a-z_][a-z0-9_]*)\\b"
    );

    private static final Pattern JOIN_ON_PAIR_PATTERN = Pattern.compile(
            "(?i)\\b([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)\\s*=\\s*([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)"
    );

    private static final Pattern SIMPLE_SELECT_BLOCK_PATTERN = Pattern.compile(
            "(?is)\\bselect\\b(.+?)\\bfrom\\b\\s+([a-z0-9_.,\\s]+?)(?=\\bwhere\\b|\\bgroup\\s+by\\b|\\border\\s+by\\b|\\)|$)"
    );

    private static final Pattern SELF_RATIO_PATTERN = Pattern.compile(
            "(?i)\\b([a-z0-9_$.]+)\\s*/\\s*nullif\\s*\\(\\s*\\1\\s*,"
    );

    private static final Pattern AGGREGATE_CALL_START = Pattern.compile(
            "(?i)\\b(sum|count|avg|min|max)\\s*\\("
    );

    private static final Pattern FILTER_LITERAL_PREDICATE_PATTERN = Pattern.compile(
            "(?i)\\b([a-z_][a-z0-9_]*)\\.([a-z_][a-z0-9_]*)\\s*(?:=|!=|<>|ilike|like)\\s*'[^']+'"
    );

    private static final Set<String> DESCRIPTIVE_COL_SUFFIXES = Set.of("_name", "_title", "_label");
    private static final Set<String> GENERIC_QUALIFIER_WORDS = Set.of(
            "name", "title", "label", "id", "code", "key", "type", "date", "time"
    );
    private static final Set<String> TEMPORAL_CONCEPT_TOKENS = Set.of(
            "time", "date", "month", "monthly", "year", "yearly",
            "quarter", "quarterly", "week", "weekly", "day", "daily",
            "bucket", "period", "granularity"
    );
    private static final Set<String> SQL_KEYWORDS_OR_SCHEMAS = Set.of(
            "public", "information_schema", "pg_catalog", "dbo", "sys",
            "select", "from", "where", "join", "on", "and", "or", "as", "case", "when", "then", "else", "end",
            "group", "order", "having", "limit", "offset", "union", "intersect", "except",
            "left", "right", "inner", "outer", "full", "cross"
    );
    private static final Set<String> NON_COLUMN_WORDS = Set.of(
            "select", "from", "where", "group", "by", "order", "having", "limit", "offset",
            "join", "inner", "left", "right", "full", "cross", "on", "using", "and", "or", "not",
            "in", "is", "null", "true", "false", "case", "when", "then", "else", "end", "as",
            "distinct", "cast", "over", "partition", "rows", "range", "between", "current_date",
            "current_timestamp", "interval", "sum", "count", "avg", "min", "max", "coalesce",
            "nullif", "rank", "dense_rank", "row_number", "asc", "desc", "with", "union", "all",
            "numeric", "integer", "int", "bigint", "decimal", "date", "timestamp", "text", "varchar"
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

        try {
            var statement = CCJSqlParserUtil.parse(sql);
            if (!(statement instanceof Select select)) {
                throw new IllegalArgumentException("SELECT required");
            }

            PlainSelect primary = extractPrimaryPlainSelect(select);
            if (primary == null) {
                throw new IllegalArgumentException("Unsupported outer query shape");
            }

            Set<String> errors = new LinkedHashSet<>();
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
            if (requiresTimeBucketing && EXTRACT_PERIOD_CALL_PATTERN.matcher(fullSqlLower).find()) {
                String q = plan.originalQuestion() == null ? "" : plan.originalQuestion();
                if (TREND_INTENT_PATTERN.matcher(q).find() && !SEASONALITY_INTENT_PATTERN.matcher(q).find()) {
                    errors.add("Use DATE_TRUNC instead of EXTRACT for chronological time-series trend buckets");
                }
            }
            if (DATE_MINUS_INTERVAL_CMP_PATTERN.matcher(fullSqlLower).find()) {
                errors.add("Invalid date-interval comparison (date minus date is integer days, not INTERVAL)");
            }
            if (SCALAR_SUBQUERY_IN_PREDICATE.matcher(fullSqlLower).find()) {
                errors.add("Scalar subquery in comparison/BETWEEN predicate is not allowed");
            }
            if (SELF_RATIO_PATTERN.matcher(fullSqlLower).find()) {
                errors.add("Degenerate ratio detected (numerator equals denominator)");
            }
            if (hasNestedAggregate(fullSqlLower)) {
                errors.add("Nested aggregate function calls are not allowed");
            }
            if (effectiveSnapshot != null) {
                validateSchemaBindingsAndJoins(effectiveSnapshot, fullSqlLower, errors);
            }
            validateBoundFilterColumns(plan, fullSqlLower, errors);
            for (String term : plan.aggregationGrain()) {
                String column = dimensionColumn(plan, term);
                if (column != null && (containsIdentifier(groupSql, column) || containsIdentifier(fullSqlLower, column))) {
                    continue;
                }
                if ((isTemporalTerm(term) || isTemporalConcept(term))
                        && (hasTimeBucket || hasTemporalSignal || !requiresTimeBucketing)) {
                    continue;
                }
                String normTerm = norm(term).replace(' ', '_');
                if (containsIdentifier(fullSqlLower, normTerm)
                        || containsIdentifier(fullSqlLower, normTerm + "_id")
                        || containsIdentifier(fullSqlLower, normTerm + "_name")) {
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
                boolean syntheticTemporalTerm = isTemporalTerm(t.dimensionTerm()) || isTemporalConcept(t.dimensionTerm());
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
                if ((t.startInclusive() != null || t.endExclusive() != null)
                        && whereSql.isBlank() && !fullSqlLower.contains(" where ")) {
                    errors.add("Missing time filter predicate for: " + t.dimensionTerm());
                }
            }
            for (var ranking : plan.rankings()) {
                boolean hasWindowOrOrder = hasWindowRank || !orderSql.isBlank() || hasSetOperation;
                if (!hasWindowOrOrder) errors.add("Missing ranking: " + ranking.measureTerm());
                if (!ranking.partitionTerms().isEmpty() && fullSqlLower.contains("over (") && !fullSqlLower.contains("partition by")) {
                    errors.add("Missing ranking partition: " + ranking.measureTerm());
                }
                if (ranking.topN() != null) {
                    boolean hasLimitOrRankFilter = RANK_FILTER_PATTERN.matcher(fullSqlLower).matches()
                            || primary.getLimit() != null || primary.getFetch() != null || hasSetOperation;
                    if (!hasLimitOrRankFilter) errors.add("Missing top-N limit for ranking: " + ranking.measureTerm());
                }
            }
            for (var sort : plan.sorting()) {
                if (orderSql.isBlank() && !hasSetOperation) errors.add("Missing ORDER BY: " + sort.conceptTerm());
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
            throw new IllegalArgumentException("SQL AST parsing failed: " + e.getMessage(), e);
        }
    }

    private void validateBoundFilterColumns(ResolvedAnalyticalRequest plan, String sqlLower, Set<String> errors) {
        if (plan.dimensions() == null || plan.dimensions().isEmpty()) {
            return;
        }
        Map<String, ResolvedAnalyticalRequest.Binding> dimByTerm = new HashMap<>();
        Map<String, Set<String>> descriptiveColsByTable = new HashMap<>();
        Set<String> allowedBoundCols = new HashSet<>();

        for (var d : plan.dimensions()) {
            if (d.businessTerm() != null) dimByTerm.put(norm(d.businessTerm()), d);
            if (d.column() != null && !d.column().isBlank()) {
                String colLower = d.column().toLowerCase(Locale.ROOT);
                allowedBoundCols.add(colLower);
                if (d.table() != null && !d.table().isBlank() && hasDescriptiveSuffix(colLower)) {
                    descriptiveColsByTable.computeIfAbsent(d.table().toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(colLower);
                }
            }
        }

        Set<String> literalCols = new LinkedHashSet<>();
        Matcher m = FILTER_LITERAL_PREDICATE_PATTERN.matcher(sqlLower);
        while (m.find()) literalCols.add(m.group(2).toLowerCase(Locale.ROOT));
        if (literalCols.isEmpty()) return;

        if (plan.filters() != null && !plan.filters().isEmpty()) {
            for (var f : plan.filters()) {
                ResolvedAnalyticalRequest.Binding bound = dimByTerm.get(norm(f.dimensionTerm()));
                if (bound == null || bound.column() == null || bound.column().isBlank()) continue;
                String boundCol = bound.column().toLowerCase(Locale.ROOT);
                for (String col : literalCols) {
                    if (!col.equals(boundCol) && !allowedBoundCols.contains(col) && hasDescriptiveSuffix(col)) {
                        errors.add("Filter column mismatch for '" + f.dimensionTerm()
                                + "': expected bound column '" + boundCol + "' instead of '" + col + "'");
                    }
                }
            }
        }

        Set<String> questionTokens = tokenizeWords(plan.originalQuestion());
        if (questionTokens.isEmpty()) return;

        for (var d : plan.dimensions()) {
            if (d.table() == null || d.column() == null) continue;
            String tableLower = d.table().toLowerCase(Locale.ROOT);
            String boundCol = d.column().toLowerCase(Locale.ROOT);
            if (!hasDescriptiveSuffix(boundCol)) continue;
            Set<String> siblingDescriptiveCols = descriptiveColsByTable.getOrDefault(tableLower, Set.of());
            if (siblingDescriptiveCols.size() < 2) continue;
            Set<String> termTokens = tokenizeWords(d.businessTerm());
            boolean questionMentionsSpecificQualifier = termTokens.stream()
                    .anyMatch(tok -> !GENERIC_QUALIFIER_WORDS.contains(tok) && questionTokens.contains(tok));
            if (!questionMentionsSpecificQualifier) continue;
            for (String col : literalCols) {
                if (!col.equals(boundCol) && siblingDescriptiveCols.contains(col)) {
                    errors.add("Filter column mismatch for '" + d.businessTerm()
                            + "': expected bound column '" + boundCol + "' instead of sibling '" + col + "'");
                }
            }
        }
    }

    private boolean hasDescriptiveSuffix(String colLower) {
        return DESCRIPTIVE_COL_SUFFIXES.stream().anyMatch(colLower::endsWith);
    }

    private Set<String> tokenizeWords(String text) {
        if (text == null || text.isBlank()) return Set.of();
        String[] parts = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim().split("\\s+");
        Set<String> out = new LinkedHashSet<>();
        for (String p : parts) if (!p.isBlank()) out.add(p);
        return out;
    }

    private boolean hasNestedAggregate(String sqlLower) {
        Matcher m = AGGREGATE_CALL_START.matcher(sqlLower);
        while (m.find()) {
            int openParen = sqlLower.indexOf('(', m.end() - 1);
            if (openParen < 0) continue;
            int closeParen = findMatchingCloseParen(sqlLower, openParen);
            if (closeParen <= openParen) continue;
            String inside = sqlLower.substring(openParen + 1, closeParen);
            if (AGGREGATE_CALL_START.matcher(inside).find()) return true;
        }
        return false;
    }

    private void validateSchemaBindingsAndJoins(SchemaSnapshot snapshot, String sqlLower, Set<String> errors) {
        if (snapshot.tables() == null || snapshot.tables().isEmpty()) return;

        Map<String, Set<String>> tableColumns = new HashMap<>();
        Map<String, Set<String>> tablesByColumn = new HashMap<>();
        for (var t : snapshot.tables()) {
            if (t.name() == null) continue;
            String tLower = t.name().toLowerCase(Locale.ROOT);
            Set<String> cols = new HashSet<>();
            if (t.columns() != null) {
                for (var c : t.columns()) {
                    if (c.name() != null) {
                        String cLower = c.name().toLowerCase(Locale.ROOT);
                        cols.add(cLower);
                        tablesByColumn.computeIfAbsent(cLower, k -> new LinkedHashSet<>()).add(tLower);
                    }
                }
            }
            tableColumns.put(tLower, cols);
        }

        Map<String, Set<String>> cteOutputColumns = new LinkedHashMap<>();
        Set<String> cteStarOutputs = new HashSet<>();
        List<CteSpan> cteSpans = new ArrayList<>();
        Matcher cteMatcher = CTE_BLOCK_PATTERN.matcher(sqlLower);
        while (cteMatcher.find()) {
            String cteName = cteMatcher.group(1).toLowerCase(Locale.ROOT);
            int openParen = sqlLower.indexOf('(', cteMatcher.end() - 1);
            int closeParen = openParen >= 0 ? findMatchingCloseParen(sqlLower, openParen) : -1;
            String cteBody = (openParen >= 0 && closeParen > openParen) ? sqlLower.substring(openParen + 1, closeParen) : "";

            Set<String> projectedCols = new LinkedHashSet<>();
            if (cteMatcher.group(2) != null && !cteMatcher.group(2).isBlank()) {
                for (String part : cteMatcher.group(2).split(",")) {
                    String col = part.trim().toLowerCase(Locale.ROOT);
                    if (!col.isBlank()) projectedCols.add(col);
                }
            } else if (!cteBody.isBlank()) {
                extractCteProjectedColumns(cteBody, projectedCols, cteStarOutputs, cteName);
            }
            cteOutputColumns.put(cteName, projectedCols);
            if (openParen >= 0 && closeParen > openParen) cteSpans.add(new CteSpan(cteName, openParen + 1, closeParen));
        }

        Set<String> visibleCtesSoFar = new HashSet<>();
        for (CteSpan span : cteSpans) {
            String cteBody = sqlLower.substring(span.start, span.end);
            Set<String> localAliases = collectDeclaredAliases(cteBody);
            localAliases.addAll(visibleCtesSoFar);
            Matcher refMatcher = QUALIFIED_REF_PATTERN.matcher(cteBody);
            while (refMatcher.find()) {
                String qualifier = refMatcher.group(1).toLowerCase(Locale.ROOT);
                if (SQL_KEYWORDS_OR_SCHEMAS.contains(qualifier)) continue;
                if (!localAliases.contains(qualifier) && !tableColumns.containsKey(qualifier)) {
                    errors.add("Out-of-scope alias '" + qualifier + "' in CTE '" + span.name + "'");
                }
            }
            visibleCtesSoFar.add(span.name);
        }

        Map<String, String> aliasToSource = new HashMap<>();
        Set<String> declaredAliases = new HashSet<>();
        Matcher aliasMatcher = FROM_OR_JOIN_ALIAS_PATTERN.matcher(sqlLower);
        while (aliasMatcher.find()) {
            String tableOrCte = aliasMatcher.group(2).toLowerCase(Locale.ROOT);
            String alias = aliasMatcher.group(3) == null ? tableOrCte : aliasMatcher.group(3).toLowerCase(Locale.ROOT);
            if (!SQL_KEYWORDS_OR_SCHEMAS.contains(tableOrCte)) {
                aliasToSource.put(alias, tableOrCte);
                aliasToSource.putIfAbsent(tableOrCte, tableOrCte);
                declaredAliases.add(alias);
                declaredAliases.add(tableOrCte);
            }
        }
        Matcher derivedAliasMatcher = DERIVED_TABLE_ALIAS_PATTERN.matcher(sqlLower);
        while (derivedAliasMatcher.find()) {
            String alias = derivedAliasMatcher.group(1).toLowerCase(Locale.ROOT);
            if (!SQL_KEYWORDS_OR_SCHEMAS.contains(alias)) declaredAliases.add(alias);
        }

        Matcher refMatcher = QUALIFIED_REF_PATTERN.matcher(sqlLower);
        while (refMatcher.find()) {
            String qualifier = refMatcher.group(1).toLowerCase(Locale.ROOT);
            String col = refMatcher.group(2).toLowerCase(Locale.ROOT);
            if (SQL_KEYWORDS_OR_SCHEMAS.contains(qualifier)) continue;
            if (!declaredAliases.contains(qualifier) && !cteOutputColumns.containsKey(qualifier) && !tableColumns.containsKey(qualifier)) {
                errors.add("Undeclared table alias '" + qualifier + "' in " + qualifier + "." + col);
                continue;
            }
            String resolvedSource = aliasToSource.getOrDefault(qualifier, qualifier);
            if (tableColumns.containsKey(resolvedSource)) {
                if (!tableColumns.get(resolvedSource).contains(col)) {
                    errors.add("Unknown column reference " + qualifier + "." + col + " (table " + resolvedSource + ")");
                }
            } else if (cteOutputColumns.containsKey(resolvedSource) && !cteStarOutputs.contains(resolvedSource)) {
                Set<String> cteCols = cteOutputColumns.get(resolvedSource);
                if (!cteCols.isEmpty() && !cteCols.contains(col)) {
                    errors.add("Column " + qualifier + "." + col + " is not projected by its CTE/derived table");
                }
            }
        }

        validateUnqualifiedColumnsInSimpleBlocks(tableColumns, tablesByColumn, cteOutputColumns, sqlLower, errors);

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
                if (lSrc == null || rSrc == null
                        || cteOutputColumns.containsKey(lSrc) || cteOutputColumns.containsKey(rSrc)
                        || !tableColumns.containsKey(lSrc) || !tableColumns.containsKey(rSrc)
                        || lSrc.equals(rSrc)) {
                    continue;
                }
                String fwd = lSrc + "." + lCol + "=" + rSrc + "." + rCol;
                String rev = rSrc + "." + rCol + "=" + lSrc + "." + lCol;
                if (!allowedPairs.contains(fwd) && !allowedPairs.contains(rev)) {
                    errors.add("Unverified join predicate: " + lAlias + "." + lCol + " = " + rAlias + "." + rCol);
                }
            }
        }
    }

    private void extractCteProjectedColumns(String cteBody, Set<String> projectedCols, Set<String> cteStarOutputs, String cteName) {
        String selectList = findTopLevelSelectList(cteBody);
        if (selectList == null) return;
        if (selectList.contains("*")) {
            cteStarOutputs.add(cteName);
            return;
        }
        int depth = 0;
        StringBuilder current = new StringBuilder();
        List<String> items = new ArrayList<>();
        for (int i = 0; i < selectList.length(); i++) {
            char ch = selectList.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')') depth = Math.max(0, depth - 1);
            if (ch == ',' && depth == 0) {
                items.add(current.toString());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        if (!current.isEmpty()) items.add(current.toString());
        for (String raw : items) {
            String item = raw.trim();
            if (item.isEmpty()) continue;
            Matcher asAlias = Pattern.compile("(?is)^.+\\bas\\s+([a-z_][a-z0-9_]*)\\s*$").matcher(item);
            if (asAlias.matches()) {
                projectedCols.add(asAlias.group(1).toLowerCase(Locale.ROOT));
                continue;
            }
            Matcher qualCol = Pattern.compile("(?is)^(?:[a-z_][a-z0-9_]*\\.)?([a-z_][a-z0-9_]*)\\s*$").matcher(item);
            if (qualCol.matches()) {
                projectedCols.add(qualCol.group(1).toLowerCase(Locale.ROOT));
                continue;
            }
            Matcher implicitAlias = TOP_LEVEL_SELECT_ALIAS_PATTERN.matcher("x " + item);
            if (implicitAlias.find()) projectedCols.add(implicitAlias.group(1).toLowerCase(Locale.ROOT));
        }
    }

    @Nullable
    private String findTopLevelSelectList(String body) {
        String lower = body.toLowerCase(Locale.ROOT);
        int selectIdx = lower.indexOf("select");
        if (selectIdx < 0) return null;
        int start = selectIdx + 6;
        int depth = 0;
        for (int i = start; i < body.length() - 3; i++) {
            char ch = body.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && regionMatchesWord(body, i, "from")) {
                return body.substring(start, i);
            }
        }
        return null;
    }

    private boolean regionMatchesWord(String text, int index, String word) {
        int end = index + word.length();
        if (end > text.length() || !text.regionMatches(true, index, word, 0, word.length())) return false;
        boolean prevOk = index == 0 || (!Character.isLetterOrDigit(text.charAt(index - 1)) && text.charAt(index - 1) != '_');
        boolean nextOk = end == text.length() || (!Character.isLetterOrDigit(text.charAt(end)) && text.charAt(end) != '_');
        return prevOk && nextOk;
    }

    private Set<String> collectDeclaredAliases(String sqlSlice) {
        Set<String> aliases = new HashSet<>();
        Matcher m = FROM_OR_JOIN_ALIAS_PATTERN.matcher(sqlSlice);
        while (m.find()) {
            String src = m.group(2).toLowerCase(Locale.ROOT);
            String alias = m.group(3) == null ? src : m.group(3).toLowerCase(Locale.ROOT);
            if (!SQL_KEYWORDS_OR_SCHEMAS.contains(src)) { aliases.add(src); aliases.add(alias); }
        }
        Matcher dm = DERIVED_TABLE_ALIAS_PATTERN.matcher(sqlSlice);
        while (dm.find()) {
            String alias = dm.group(1).toLowerCase(Locale.ROOT);
            if (!SQL_KEYWORDS_OR_SCHEMAS.contains(alias)) aliases.add(alias);
        }
        return aliases;
    }

    private int findMatchingCloseParen(String text, int openIndex) {
        int depth = 0;
        for (int i = openIndex; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')') { depth--; if (depth == 0) return i; }
        }
        return -1;
    }

    private record CteSpan(String name, int start, int end) {}

    private void validateUnqualifiedColumnsInSimpleBlocks(
            Map<String, Set<String>> tableColumns,
            Map<String, Set<String>> tablesByColumn,
            Map<String, Set<String>> cteOutputColumns,
            String sqlLower,
            Set<String> errors
    ) {
        Matcher blockMatcher = SIMPLE_SELECT_BLOCK_PATTERN.matcher(sqlLower);
        while (blockMatcher.find()) {
            String selectPart = blockMatcher.group(1);
            if (selectPart.contains("*")) continue;
            String fromPart = blockMatcher.group(2);
            Set<String> allowedInBlock = new HashSet<>();
            Set<String> sourcesInBlock = new HashSet<>();
            Set<String> aliasesInBlock = new HashSet<>();
            boolean referencesCte = false;
            Matcher srcMatcher = FROM_OR_JOIN_ALIAS_PATTERN.matcher("from " + fromPart);
            boolean allKnown = true;
            while (srcMatcher.find()) {
                String src = srcMatcher.group(2).toLowerCase(Locale.ROOT);
                String alias = srcMatcher.group(3) == null ? src : srcMatcher.group(3).toLowerCase(Locale.ROOT);
                if (SQL_KEYWORDS_OR_SCHEMAS.contains(src)) continue;
                sourcesInBlock.add(src);
                aliasesInBlock.add(alias);
                if (cteOutputColumns.containsKey(src)) referencesCte = true;
                if (tableColumns.containsKey(src)) allowedInBlock.addAll(tableColumns.get(src));
                else if (cteOutputColumns.containsKey(src) && !cteOutputColumns.get(src).isEmpty()) allowedInBlock.addAll(cteOutputColumns.get(src));
                else allKnown = false;
            }
            if (referencesCte || !allKnown || allowedInBlock.isEmpty()) continue;
            String stripped = selectPart.replaceAll("(?i)\\bas\\s+[a-z_][a-z0-9_]*", " ")
                    .replaceAll("(?i)\\b[a-z_][a-z0-9_]*\\.[a-z_][a-z0-9_]*", " ");
            Matcher wordMatcher = Pattern.compile("\\b([a-z_][a-z0-9_]*)\\b(?!\\s*\\()").matcher(stripped);
            while (wordMatcher.find()) {
                String tok = wordMatcher.group(1).toLowerCase(Locale.ROOT);
                if (NON_COLUMN_WORDS.contains(tok) || aliasesInBlock.contains(tok) || cteOutputColumns.containsKey(tok)) continue;
                if (!allowedInBlock.contains(tok) && tok.contains("_")) {
                    Set<String> ownerTables = tablesByColumn.getOrDefault(tok, Set.of());
                    if (!ownerTables.isEmpty() && ownerTables.stream().noneMatch(sourcesInBlock::contains)) {
                        errors.add("Unknown unqualified column '" + tok + "' in block referencing " + sourcesInBlock);
                    }
                }
            }
        }
    }

    private String stripCommentsAndLiterals(String sql) {
        return sql.replaceAll("--[^\\n]*|/\\*[\\s\\S]*?\\*/", " ").replaceAll("'[^']*'", "''");
    }

    private SchemaSnapshot resolveSnapshotSafely(String connectionId) {
        if (schemaKnowledgeService == null || connectionId == null) return null;
        try { return schemaKnowledgeService.current(connectionId); } catch (RuntimeException ex) { return null; }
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
            for (var body : setOp.getSelects()) if (body instanceof PlainSelect ps) return ps;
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
        for (var mapping : plan.dimensions()) if (norm(mapping.businessTerm()).equals(target)) return mapping.column();
        return null;
    }

    private boolean isTemporalTerm(String term) {
        String n = norm(term);
        return n.equals("time") || n.equals("date") || n.equals("month") || n.equals("monthly")
                || n.equals("year") || n.equals("yearly") || n.equals("quarter") || n.equals("quarterly")
                || n.equals("week") || n.equals("weekly") || n.equals("day") || n.equals("daily");
    }

    private boolean isTemporalConcept(String term) {
        Set<String> tokens = tokenizeWords(term);
        if (tokens.isEmpty()) return false;
        for (String tok : tokens) {
            if (TEMPORAL_CONCEPT_TOKENS.contains(tok)) return true;
        }
        return false;
    }

    private boolean containsIdentifier(String sql, String identifier) {
        if (sql == null || sql.isBlank() || identifier == null || identifier.isBlank()) return false;
        return Pattern.compile("(?s).*\\b" + Pattern.quote(identifier.toLowerCase(Locale.ROOT)) + "\\b.*").matcher(sql).matches();
    }

    private String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }
}