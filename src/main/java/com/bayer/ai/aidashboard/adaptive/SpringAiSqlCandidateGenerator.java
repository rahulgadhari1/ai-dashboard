package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
@Slf4j
public class SpringAiSqlCandidateGenerator implements SqlCandidateGenerator {

    private static final Pattern FORBIDDEN_COLS_BLOCK =
            Pattern.compile("FORBIDDEN_COLUMNS:\\s*([^.\\n]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FORBIDDEN_JOINS_BLOCK =
            Pattern.compile("FORBIDDEN_JOIN_PREDICATES:\\s*([^.\\n]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNKNOWN_COL_REF =
            Pattern.compile("Unknown column reference\\s+[a-zA-Z0-9_]+\\.([a-zA-Z0-9_]+)\\s*\\(table\\s+([a-zA-Z0-9_.-]+)\\)",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern MISSING_FROM_TABLE =
            Pattern.compile("missing FROM-clause entry for table\\s+\"?([a-zA-Z0-9_.-]+)\"?",
                    Pattern.CASE_INSENSITIVE);

    private record DiagnosticConstraints(
            Set<String> forbiddenColumnsFlat,
            Set<String> forbiddenJoinPredicates,
            Map<String, Set<String>> forbiddenColumnsByTable,
            Set<String> missingFromTables
    ) {}

    private final ChatClient chatClient;
    private final SchemaGraphService schemaGraphService;
    private final MetricRegistry metricRegistry;
    private final TemporalContractAdapter temporalContractAdapter;
    private final MultiFactCteSkeletonBuilder cteSkeletonBuilder;

    public SpringAiSqlCandidateGenerator(ChatClient chatClient) {
        this(chatClient, new SchemaGraphService(), new NoopMetricRegistry(), new MultiFactCteSkeletonBuilder());
    }

    public SpringAiSqlCandidateGenerator(
            ChatClient chatClient,
            @Nullable SchemaGraphService schemaGraphService,
            @Nullable MetricRegistry metricRegistry
    ) {
        this(chatClient, schemaGraphService, metricRegistry, new MultiFactCteSkeletonBuilder());
    }

    public SpringAiSqlCandidateGenerator(
            ChatClient chatClient,
            @Nullable SchemaGraphService schemaGraphService,
            @Nullable MetricRegistry metricRegistry,
            @Nullable MultiFactCteSkeletonBuilder cteSkeletonBuilder
    ) {
        this.chatClient = chatClient;
        this.schemaGraphService = schemaGraphService == null ? new SchemaGraphService() : schemaGraphService;
        this.metricRegistry = metricRegistry == null ? new NoopMetricRegistry() : metricRegistry;
        this.temporalContractAdapter = new TemporalContractAdapter(new TemporalContractExtractor());
        this.cteSkeletonBuilder = cteSkeletonBuilder == null ? new MultiFactCteSkeletonBuilder() : cteSkeletonBuilder;
    }

    @Autowired
    public SpringAiSqlCandidateGenerator(
            ChatClient chatClient,
            @Nullable SchemaGraphService schemaGraphService,
            @Nullable ObjectProvider<MetricRegistry> metricRegistryProvider,
            @Nullable ObjectProvider<TemporalContractAdapter> temporalContractAdapterProvider,
            @Nullable ObjectProvider<MultiFactCteSkeletonBuilder> cteSkeletonBuilderProvider
    ) {
        this.chatClient = chatClient;
        this.schemaGraphService = schemaGraphService == null ? new SchemaGraphService() : schemaGraphService;
        this.metricRegistry = metricRegistryProvider == null
                ? new NoopMetricRegistry()
                : metricRegistryProvider.getIfAvailable(NoopMetricRegistry::new);
        this.temporalContractAdapter = temporalContractAdapterProvider == null
                ? new TemporalContractAdapter(new TemporalContractExtractor())
                : temporalContractAdapterProvider.getIfAvailable(
                () -> new TemporalContractAdapter(new TemporalContractExtractor()));
        this.cteSkeletonBuilder = cteSkeletonBuilderProvider == null
                ? new MultiFactCteSkeletonBuilder()
                : cteSkeletonBuilderProvider.getIfAvailable(MultiFactCteSkeletonBuilder::new);
    }

    @Override
    public String generate(String question, SchemaSnapshot schema,
                           List<SemanticCatalogService.Mapping> mappings, List<String> examples, String diagnostic) {
        throw new UnsupportedOperationException("Use generateResolved with verified semantic bindings");
    }

    @Override
    public String generateResolved(String question, SchemaSnapshot schema,
                                   ResolvedAnalyticalRequest resolved, String semanticPrompt,
                                   List<String> examples, String diagnostic) {
        return generateResolved(question, schema, resolved, semanticPrompt, examples, diagnostic,
                CompiledExpressionPlan.empty(resolved));
    }

    public String generateResolved(String question, SchemaSnapshot schema,
                                   ResolvedAnalyticalRequest resolved, String semanticPrompt,
                                   List<String> examples, String diagnostic,
                                   CompiledExpressionPlan expressions) {
        if (!schema.fingerprint().equals(expressions.schemaFingerprint())
                || !schema.connectionId().equals(expressions.connectionId())) {
            throw new IllegalArgumentException("Expression plan schema/connection mismatch");
        }
        if (resolved.needsClarification()
                || !schema.fingerprint().equals(resolved.schemaFingerprint())
                || !schema.connectionId().equals(resolved.connectionId())) {
            throw new IllegalArgumentException("Semantic bindings unresolved or schema changed");
        }

        SemanticExpressionPreflight.requireValid(resolved);
        AnalyticalTemporalContract temporalContract = temporalContractAdapter.resolve(resolved);
        SchemaGraphService.SchemaGraph graph = schemaGraphService.build(schema);
        Set<String> relevantTables = collectRelevantTables(schema, resolved, graph);
        Set<String> boundSources = new LinkedHashSet<>();
        Set<String> measureSources = new LinkedHashSet<>();
        for (var b : resolved.dimensions()) {
            if (b.table() != null) boundSources.add(b.table().toLowerCase(Locale.ROOT));
        }
        for (var b : resolved.measures()) {
            if (b.table() != null) {
                String t = b.table().toLowerCase(Locale.ROOT);
                boundSources.add(t);
                measureSources.add(t);
            }
        }

        if (graph != null && !graph.adjacency().isEmpty()) {
            for (String from : boundSources) {
                for (String to : boundSources) {
                    if (!from.equals(to)) {
                        for (var edge : graph.shortestPath(from, to)) {
                            relevantTables.add(edge.fromTable().toLowerCase(Locale.ROOT));
                            relevantTables.add(edge.toTable().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        }

        DiagnosticConstraints diagConstraints = extractDiagnosticConstraints(diagnostic);
        if (!diagConstraints.missingFromTables().isEmpty()) {
            relevantTables.addAll(diagConstraints.missingFromTables());
            log.info("Adding missing FROM-clause tables from diagnostic into candidate scope: connection={}, tables={}",
                    resolved.connectionId(), diagConstraints.missingFromTables());
        }

        List<SchemaSnapshot.TableInfo> tablesToInclude = relevantTables.isEmpty()
                ? schema.tables()
                : schema.tables().stream()
                .filter(t -> t.name() != null && relevantTables.contains(t.name().toLowerCase(Locale.ROOT)))
                .toList();
        if (tablesToInclude.isEmpty()) {
            tablesToInclude = schema.tables();
        }

        Map<String, Set<String>> allowlistByTable = new LinkedHashMap<>();
        for (var t : tablesToInclude) {
            String tableKey = normalizeTableKey(t.schema(), t.name());
            String shortName = t.name() == null ? "" : t.name().toLowerCase(Locale.ROOT).trim();
            Set<String> blockedCols = diagConstraints.forbiddenColumnsByTable().getOrDefault(shortName, Set.of());
            Set<String> cols = new LinkedHashSet<>();
            if (t.columns() != null) {
                for (var c : t.columns()) {
                    if (c.name() == null || c.name().isBlank()) continue;
                    String colLower = c.name().toLowerCase(Locale.ROOT);
                    if (!blockedCols.contains(colLower)) {
                        cols.add(colLower);
                    }
                }
            }
            allowlistByTable.put(tableKey, cols);
        }

        boolean hasForeignKeys = schema.foreignKeys() != null && !schema.foreignKeys().isEmpty();
        List<String> disconnectedSources = new ArrayList<>();
        if (hasForeignKeys && graph != null && !graph.adjacency().isEmpty() && boundSources.size() > 1) {
            for (String source : boundSources) {
                boolean hasAllowlistColumns = hasColumnsInAllowlist(allowlistByTable, source);
                boolean connectedToAny = boundSources.stream()
                        .anyMatch(other -> !source.equals(other) && !graph.shortestPath(source, other).isEmpty());
                if (!connectedToAny) {
                    disconnectedSources.add(source);
                    log.warn(
                            "Disconnected FK source '{}' in schema graph (hasAllowlistColumns={}); proceeding with tolerance (ALLOWED_JOINS governs joins)",
                            source,
                            hasAllowlistColumns
                    );
                }
            }
        }

        List<SchemaSnapshot.ForeignKeyInfo> relevantFks = schema.foreignKeys() == null
                ? List.of()
                : schema.foreignKeys().stream()
                .filter(fk -> fk.sourceTable() != null && fk.targetTable() != null
                        && hasTable(allowlistByTable, fk.sourceTable())
                        && hasTable(allowlistByTable, fk.targetTable()))
                .toList();

        String allowlistBlock = allowlistByTable.entrySet().stream()
                .map(e -> e.getKey() + " -> [" + String.join(", ", e.getValue()) + "]")
                .collect(Collectors.joining("\n"));

        List<String> allowedJoins = relevantFks.stream()
                .map(fk -> fk.sourceTable().toLowerCase(Locale.ROOT) + "." + fk.sourceColumn().toLowerCase(Locale.ROOT)
                        + " = " + fk.targetTable().toLowerCase(Locale.ROOT) + "." + fk.targetColumn().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();

        String joinsSection = allowedJoins.isEmpty()
                ? "NONE (no cross-table joins are authorized without verified relationships)"
                : String.join("\n", allowedJoins);

        MultiFactCteSkeletonBuilder.SkeletonPlan skeletonPlan = cteSkeletonBuilder.build(
                schema, graph, resolved, temporalContract, expressions
        );

        String keyOverlapHints = buildSharedKeyHints(allowlistByTable);
        String tableReachabilitySummary = buildTableReachabilitySummary(allowlistByTable, relevantFks);
        String tableGroupingCapabilities = buildTableGroupingCapabilities(allowlistByTable, relevantFks);
        String factGrainIntersection = buildFactGrainIntersection(allowlistByTable, measureSources);
        String boundFilterBindings = buildBoundFilterBindings(resolved);
        String columnOwnersSection = buildColumnOwnersSection(allowlistByTable, resolved, diagConstraints);
        String safeJoinKeysSection = buildSafeJoinKeysSection(allowlistByTable, relevantFks);

        String absenceSummary = buildAbsenceSummary(allowlistByTable, resolved);
        for (var binding : java.util.stream.Stream.concat(resolved.dimensions().stream(), resolved.measures().stream()).toList()) {
            if (binding.table() == null || binding.column() == null) continue;
            String key = normalizeTableKey(binding.schema(), binding.table());
            if (!allowlistByTable.containsKey(key) || !allowlistByTable.get(key).contains(binding.column().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Verified binding absent from SQL context: " + key + "." + binding.column());
            }
        }

        List<String> boundedExamples = ((diagnostic != null && !diagnostic.isBlank()) || examples == null)
                ? List.of()
                : examples.stream().limit(1).toList();

        String bucketDirective = temporalContract.requiresTimeBucketing()
                ? "Honor the requested time-series buckets in SEMANTIC_PLAN using DATE_TRUNC('<granularity>', <date_col>) rather than EXTRACT(...)."
                : "When no time-series bucket is requested, do NOT use DATE_TRUNC, EXTRACT, date_part, strftime, or to_char in GROUP BY or SELECT projections; only use date comparisons in WHERE/CASE when filtering.";

        String lookbackDirective = temporalContract.hasLookbackWindows()
                ? "Apply rolling/horizon lookback windows as predicate filters (WHERE/HAVING) rather than forcing time-bucketed GROUP BY columns unless requested."
                : "";

        String dialectDateRule = dialectDateArithmeticRule(schema.dialect());

        String systemPrompt = """
                Generate exactly one read-only SELECT statement for the supplied database dialect.
                STRICT SCHEMA LOCK:
- Use ONLY tables in ALLOWED_TABLES and columns in ALLOWED_COLUMNS.
- Every qualified (alias.col) and unqualified column MUST exist on that exact underlying table or CTE.
- STRICT_NO_UNBOUND_CTES: Do NOT invent CTEs or subqueries over tables outside BOUND_MEASURE_TABLES unless directly connected to a bound table via ALLOWED_JOINS.
- Every CTE must explicitly project every column and alias referenced by outer SELECT, JOIN, WHERE, GROUP BY, or ORDER BY clauses.
- NEVER invent join keys or columns on a table; if a column is not in that table's ALLOWED_COLUMNS list, you CANNOT reference or GROUP BY it from that table.
- NEVER reference any column or join predicate listed in FORBIDDEN_COLUMNS or FORBIDDEN_JOIN_PREDICATES.
- JOIN_OWNER_RULE: When a column is listed in FORBIDDEN_COLUMNS on one table, check COLUMN_OWNERS and join an owning table via ALLOWED_JOINS instead of keeping the predicate on the rejected table.
- Honor BOUND_FILTER_BINDINGS and COLUMN_OWNERS: filter on the exact bound column and join its owning table via ALLOWED_JOINS rather than substituting another table or column; prefer case-insensitive text matching (ILIKE / LOWER) for text literals.
- If DETERMINISTIC_CTE_SKELETON is provided, preserve its CTE grain, join keys, dimension joins, and DENSE_RANK/NULLIF structure on the 1st attempt.
- NEVER nest aggregate functions (e.g. SUM(SUM(...)) or SUM(x - SUM(...))).
- Every alias referenced in SELECT/WHERE/GROUP BY/ORDER BY/ON MUST be explicitly declared in that SAME query block; outer queries may ONLY qualify columns using declared CTE/table aliases (never sibling CTE source aliases).
- Every table or alias referenced in a query block (including CTEs, subqueries, and outer SELECT) MUST appear in that block's own FROM or JOIN clause.
- NEVER write scalar subqueries inside SELECT, WHERE, or BETWEEN predicates; express date windows and lookups via explicit CTEs and JOIN ... ON clauses.
- Every cross-table JOIN MUST match an edge in ALLOWED_JOINS (in either direction). Do NOT invent direct joins between tables that are not directly connected in ALLOWED_JOINS.
- Never compute a ratio with identical numerator and denominator (e.g. x / NULLIF(x, 0)).
- Use APPROVED_COMPILED_EXPRESSIONS verbatim whenever present. For any requested derived metric, ratio, window, or deficit not in APPROVED_COMPILED_EXPRESSIONS, compute it cleanly with standard SQL arithmetic (using NULLIF and CASE WHEN) from ALLOWED_COLUMNS.
- When BOUND_MEASURE_TABLES or APPROVED_COMPILED_EXPRESSIONS is empty, infer the best numeric measure column directly from ALLOWED_COLUMNS by scoring lexical overlap between non-stopword tokens of QUESTION and candidate table/column names (preferring additive metric columns over IDs/keys or unrelated inventory/stock tables when another table matches the question's measure tokens). For shares/contributions, use a 2-step CTE: aggregate in `WITH base_agg AS (SELECT <dim>, SUM(<col>) AS metric_total ... GROUP BY <dim>)` and then compute `100.0 * metric_total / NULLIF(SUM(metric_total) OVER (), 0) AS contribution_pct` in a `shares` CTE or outer SELECT. Do NOT write `SUM(SUM(...)) OVER ()`.
- CONTRIBUTION_FILTER_RULE: When computing a contribution/share query that also filters on a grouped dimension (e.g. a drill-down on one category), keep the dimension filter OUTSIDE `base_agg` and `shares` (apply `WHERE <dim> = ...` in the final outer SELECT) so the window denominator `SUM(metric_total) OVER ()` runs over all categories rather than collapsing the filtered row to 100%.
- Honor all VERIFIED DIMENSIONS, VERIFIED MEASURES, VERIFIED CALCULATIONS, FILTERS, TIME, RANKINGS, AGGREGATION GRAIN, and SORTING in SEMANTIC_PLAN.
                """ + bucketDirective + "\n"
                + (lookbackDirective.isBlank() ? "" : lookbackDirective + "\n")
                + dialectDateRule + "\n"
                + """
                Every non-aggregated column in a SELECT with GROUP BY must appear in GROUP BY (or use an aggregate/window function).
                Do NOT use window RANGE BETWEEN INTERVAL frames.
                For ranked or top-N queries, compute aggregates in one CTE, compute DENSE_RANK() or RANK() OVER (...) in a single ranking CTE, and filter/order in the outer query.
                Only return UNRESOLVED if ALLOWED_TABLES contains no usable numeric measure column for the question.
                Return SQL only. No markdown code fences. No trailing semicolon.
                """;

        String forbiddenColsSection = diagConstraints.forbiddenColumnsFlat().isEmpty()
                ? ""
                : "\nFORBIDDEN_COLUMNS:\n" + String.join("\n", diagConstraints.forbiddenColumnsFlat());

        String forbiddenJoinsSection = diagConstraints.forbiddenJoinPredicates().isEmpty()
                ? ""
                : "\nFORBIDDEN_JOIN_PREDICATES:\n" + String.join("\n", diagConstraints.forbiddenJoinPredicates());

        String missingFromSection = diagConstraints.missingFromTables().isEmpty()
                ? ""
                : "\nREQUIRED_FROM_OR_JOIN_TABLES (must be explicitly joined in the referencing block via ALLOWED_JOINS):\n"
                + String.join(", ", diagConstraints.missingFromTables());

        String skeletonSection = skeletonPlan.hasSkeleton()
                ? "\nDETERMINISTIC_CTE_SKELETON (structural blueprint; verify predicates & aliases against ALLOWED_COLUMNS):\n"
                + skeletonPlan.sqlSkeleton()
                : "";

        String unresolvedRecoveryHint = (measureSources.isEmpty()
                && diagnostic != null
                && diagnostic.toUpperCase(Locale.ROOT).contains("UNRESOLVED"))
                ? "\nUNRESOLVED_RECOVERY: No pre-approved expression was bound. Infer the primary numeric measure column from ALLOWED_COLUMNS whose table/column best matches the question's non-stopword tokens, aggregate it in a WITH base_agg AS (...) CTE, compute contribution shares in a shares CTE with 100.0 * metric_total / NULLIF(SUM(metric_total) OVER (), 0) AS contribution_pct, and apply any dimension drill-down filter in the final outer SELECT."
                : "";

        String nestedAggRepairHint = (diagnostic != null
                && diagnostic.toLowerCase(Locale.ROOT).contains("nested aggregate"))
                ? "\nNESTED_AGGREGATE_REPAIR: Do NOT write SUM(SUM(...)) or any aggregate inside another aggregate/window. "
                + "Move the GROUP BY and SUM(<col>) AS metric_total into a WITH base_agg AS (...) CTE, "
                + "then compute 100.0 * metric_total / NULLIF(SUM(metric_total) OVER (), 0) AS contribution_pct in the next CTE or outer SELECT."
                : "";

        String contributionDenominatorRepairHint = (diagnostic != null
                && diagnostic.toLowerCase(Locale.ROOT).contains("window denominator"))
                ? "\nCONTRIBUTION_DENOMINATOR_REPAIR: Move the dimension filter (e.g. WHERE <dim> ILIKE '<val>') "
                + "OUT of all CTEs and into the FINAL outer SELECT ONLY. Use this exact 3-step shape:\n"
                + "WITH base_agg AS (\n"
                + "  SELECT <dim>, SUM(<measure_col>) AS metric_total\n"
                + "  FROM <fact_table> JOIN <dim_table> ON <allowed_join>\n"
                + "  GROUP BY <dim>\n"
                + "),\n"
                + "shares AS (\n"
                + "  SELECT <dim>, metric_total,\n"
                + "         100.0 * metric_total / NULLIF(SUM(metric_total) OVER (), 0) AS contribution_pct\n"
                + "  FROM base_agg\n"
                + ")\n"
                + "SELECT <dim>, metric_total, contribution_pct FROM shares WHERE <dim> ILIKE '<filtered_value>'"
                : "";

        String userPrompt = "DIALECT: " + schema.dialect()
                + "\nBOUND_MEASURE_TABLES: " + String.join(", ", measureSources)
                + "\nALLOWED_TABLES: " + String.join(", ", allowlistByTable.keySet())
                + "\nALLOWED_COLUMNS:\n" + allowlistBlock
                + "\nALLOWED_JOINS:\n" + joinsSection
                + (safeJoinKeysSection.isBlank() ? "" : "\nSAFE_JOIN_KEYS:\n" + safeJoinKeysSection)
                + skeletonSection
                + forbiddenColsSection
                + forbiddenJoinsSection
                + missingFromSection
                + (boundFilterBindings.isBlank() ? "" : "\nBOUND_FILTER_BINDINGS:\n" + boundFilterBindings)
                + (columnOwnersSection.isBlank() ? "" : "\nCOLUMN_OWNERS:\n" + columnOwnersSection)
                + (tableReachabilitySummary.isBlank() ? "" : "\nDIRECT_FK_NEIGHBORS:\n" + tableReachabilitySummary)
                + (tableGroupingCapabilities.isBlank() ? "" : "\nTABLE_GROUPING_CAPABILITIES:\n" + tableGroupingCapabilities)
                + (factGrainIntersection.isBlank() ? "" : "\nFACT_GRAIN_INTERSECTION:\n" + factGrainIntersection)
                + (keyOverlapHints.isBlank() ? "" : "\nSHARED_KEY_COLUMNS (informational only; still obey ALLOWED_JOINS):\n" + keyOverlapHints)
                + (absenceSummary.isBlank() ? "" : "\nCOLUMN_ABSENCE_NOTES:\n" + absenceSummary)
                + "\nSEMANTIC_PLAN:\n" + semanticPrompt
                + "\nAPPROVED_COMPILED_EXPRESSIONS (preserve exact formula semantics):\n"
                + expressions.sqlByTerm()
                + formatMetricGuidance(resolved, question)
                + (boundedExamples.isEmpty() ? "" : "\nAPPROVED_EXAMPLE:\n" + boundedExamples)
                + "\nQUESTION:\n" + question
                + (diagnostic == null || diagnostic.isBlank() ? "" : "\nREPAIR_CONSTRAINTS:\n" + diagnostic)
                + unresolvedRecoveryHint
                + nestedAggRepairHint
                + contributionDenominatorRepairHint;

        boolean isRepair = diagnostic != null && !diagnostic.isBlank();
        log.info("Sending SQL prompt to LLM (local). connection={}, fingerprint={}, repair={}, tables={}/{}, boundMeasureTables={}, allowedJoins={}, multiFact={}, disconnectedSources={}, forbiddenCols={}, forbiddenJoins={}, missingFromTables={}, question='{}'",
                resolved.connectionId(), resolved.schemaFingerprint(), isRepair,
                tablesToInclude.size(), schema.tables().size(), measureSources, allowedJoins.size(), skeletonPlan.multiFact(),
                disconnectedSources, diagConstraints.forbiddenColumnsFlat().size(),
                diagConstraints.forbiddenJoinPredicates().size(), diagConstraints.missingFromTables(), question);

        String response = chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .call()
                .content();

        log.info("Received SQL response from LLM. connection={}, length={}",
                resolved.connectionId(), response == null ? 0 : response.length());

        if (response == null || response.isBlank()) {
            throw new IllegalStateException("SQL candidate generation returned an empty response");
        }

        String cleaned = response.trim()
                .replaceFirst("(?is)^```(?:sql)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .trim();

        if ("UNRESOLVED".equalsIgnoreCase(cleaned)) {
            throw new IllegalStateException(
                    "SQL candidate generation returned UNRESOLVED (allowedJoins="
                            + allowedJoins.size()
                            + ", disconnectedSources="
                            + disconnectedSources
                            + ", compiledExpressions="
                            + expressions.sqlByTerm().keySet()
                            + ")"
            );
        }

        log.info("SQL candidate ready for connection={}, length={}", resolved.connectionId(), cleaned.length());
        log.info("SQL generated = {}", cleaned);
        return cleaned;
    }

    private String buildSafeJoinKeysSection(
            Map<String, Set<String>> allowlistByTable,
            List<SchemaSnapshot.ForeignKeyInfo> relevantFks
    ) {
        Map<String, Set<String>> fkColsByTable = new LinkedHashMap<>();
        for (var fk : relevantFks) {
            if (fk.sourceTable() != null && fk.sourceColumn() != null) {
                fkColsByTable.computeIfAbsent(fk.sourceTable().toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>())
                        .add(fk.sourceColumn().toLowerCase(Locale.ROOT));
            }
        }
        List<String> lines = new ArrayList<>();
        for (var entry : allowlistByTable.entrySet()) {
            String key = entry.getKey();
            String shortName = key.contains(".") ? key.substring(key.indexOf('.') + 1) : key;
            Set<String> cols = entry.getValue();
            Set<String> fkCols = fkColsByTable.getOrDefault(shortName, Set.of());
            if (!fkCols.isEmpty()) {
                lines.add(shortName + " fk_cols=[" + String.join(", ", fkCols) + "]");
            } else {
                List<String> idCols = cols.stream().filter(c -> c.endsWith("_id")).toList();
                if (!idCols.isEmpty()) {
                    lines.add(shortName + " id_cols=[" + String.join(", ", idCols) + "]");
                }
            }
        }
        return String.join("\n", lines);
    }

    private String buildColumnOwnersSection(
            Map<String, Set<String>> allowlistByTable,
            ResolvedAnalyticalRequest resolved,
            DiagnosticConstraints diagConstraints
    ) {
        Set<String> targetCols = new LinkedHashSet<>();
        for (String ref : diagConstraints.forbiddenColumnsFlat()) {
            String bare = ref.contains(".") ? ref.substring(ref.lastIndexOf('.') + 1) : ref;
            if (!bare.isBlank()) targetCols.add(bare.toLowerCase(Locale.ROOT));
        }
        if (resolved.dimensions() != null) {
            for (var d : resolved.dimensions()) {
                if (d.column() != null && !d.column().isBlank()) {
                    targetCols.add(d.column().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (targetCols.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (String col : targetCols) {
            List<String> owners = new ArrayList<>();
            for (var entry : allowlistByTable.entrySet()) {
                if (entry.getValue().contains(col)) {
                    owners.add(entry.getKey() + "." + col);
                }
            }
            if (!owners.isEmpty()) {
                lines.add(col + " -> [" + String.join(", ", owners) + "]");
            }
        }
        return String.join("\n", lines);
    }

    private String buildBoundFilterBindings(ResolvedAnalyticalRequest resolved) {
        if (resolved.filters() == null || resolved.filters().isEmpty() || resolved.dimensions() == null) {
            return "";
        }
        Map<String, ResolvedAnalyticalRequest.Binding> byTerm = new LinkedHashMap<>();
        for (var d : resolved.dimensions()) {
            if (d.businessTerm() != null) {
                byTerm.put(d.businessTerm().trim().toLowerCase(Locale.ROOT), d);
            }
        }
        List<String> lines = new ArrayList<>();
        for (var f : resolved.filters()) {
            if (f.dimensionTerm() == null) continue;
            ResolvedAnalyticalRequest.Binding b = byTerm.get(f.dimensionTerm().trim().toLowerCase(Locale.ROOT));
            if (b != null && b.table() != null && b.column() != null) {
                lines.add(f.dimensionTerm() + " -> " + normalizeTableKey(b.schema(), b.table()) + "." + b.column());
            }
        }
        return String.join("\n", lines);
    }

    private String buildFactGrainIntersection(
            Map<String, Set<String>> allowlistByTable,
            Set<String> measureSources
    ) {
        if (measureSources.size() < 2) {
            return "";
        }
        List<Set<String>> perSourceKeys = new ArrayList<>();
        for (String src : measureSources) {
            Set<String> keys = new LinkedHashSet<>();
            for (var entry : allowlistByTable.entrySet()) {
                String k = entry.getKey();
                if (k.equals(src) || k.endsWith("." + src)) {
                    for (String col : entry.getValue()) {
                        if (col.endsWith("_id")) keys.add(col);
                    }
                }
            }
            if (!keys.isEmpty()) perSourceKeys.add(keys);
        }
        if (perSourceKeys.size() < 2) {
            return "";
        }
        Set<String> intersection = new LinkedHashSet<>(perSourceKeys.get(0));
        for (int i = 1; i < perSourceKeys.size(); i++) {
            intersection.retainAll(perSourceKeys.get(i));
        }
        return "sources=" + String.join(", ", measureSources)
                + " common_id_keys=[" + String.join(", ", intersection) + "]";
    }

    private String buildTableGroupingCapabilities(
            Map<String, Set<String>> allowlistByTable,
            List<SchemaSnapshot.ForeignKeyInfo> relevantFks
    ) {
        Map<String, Set<String>> directFkTargets = new LinkedHashMap<>();
        for (String tableKey : allowlistByTable.keySet()) {
            String shortName = tableKey.contains(".") ? tableKey.substring(tableKey.indexOf('.') + 1) : tableKey;
            directFkTargets.put(shortName, new LinkedHashSet<>());
        }
        for (var fk : relevantFks) {
            String src = fk.sourceTable().toLowerCase(Locale.ROOT);
            String tgt = fk.targetTable().toLowerCase(Locale.ROOT);
            directFkTargets.computeIfAbsent(src, k -> new LinkedHashSet<>()).add(tgt);
        }
        List<String> lines = new ArrayList<>();
        for (var entry : allowlistByTable.entrySet()) {
            String tableKey = entry.getKey();
            String shortName = tableKey.contains(".") ? tableKey.substring(tableKey.indexOf('.') + 1) : tableKey;
            List<String> keyCols = entry.getValue().stream().filter(c -> c.endsWith("_id")).toList();
            Set<String> targets = directFkTargets.getOrDefault(shortName, Set.of());
            lines.add(shortName + " has_keys=[" + String.join(", ", keyCols) + "] direct_fk_targets=[" + String.join(", ", targets) + "]");
        }
        return String.join("\n", lines);
    }

    private DiagnosticConstraints extractDiagnosticConstraints(@Nullable String diagnostic) {
        Set<String> flatCols = new LinkedHashSet<>();
        Set<String> joins = new LinkedHashSet<>();
        Map<String, Set<String>> byTable = new LinkedHashMap<>();
        Set<String> missingFromTables = new LinkedHashSet<>();
        if (diagnostic == null || diagnostic.isBlank()) {
            return new DiagnosticConstraints(flatCols, joins, byTable, missingFromTables);
        }

        Matcher colsMatcher = FORBIDDEN_COLS_BLOCK.matcher(diagnostic);
        while (colsMatcher.find()) {
            for (String item : colsMatcher.group(1).split(",")) {
                String trimmed = item.trim().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    flatCols.add(trimmed);
                    int dot = trimmed.lastIndexOf('.');
                    if (dot > 0) {
                        String tbl = trimmed.substring(0, dot);
                        String col = trimmed.substring(dot + 1);
                        byTable.computeIfAbsent(tbl, k -> new LinkedHashSet<>()).add(col);
                    }
                }
            }
        }

        Matcher unkMatcher = UNKNOWN_COL_REF.matcher(diagnostic);
        while (unkMatcher.find()) {
            String col = unkMatcher.group(1).trim().toLowerCase(Locale.ROOT);
            String tbl = unkMatcher.group(2).trim().toLowerCase(Locale.ROOT);
            int dot = tbl.lastIndexOf('.');
            String shortTbl = dot >= 0 ? tbl.substring(dot + 1) : tbl;
            flatCols.add(shortTbl + "." + col);
            byTable.computeIfAbsent(shortTbl, k -> new LinkedHashSet<>()).add(col);
        }

        Matcher missingFromMatcher = MISSING_FROM_TABLE.matcher(diagnostic);
        while (missingFromMatcher.find()) {
            String rawTbl = missingFromMatcher.group(1).trim().toLowerCase(Locale.ROOT);
            int dot = rawTbl.lastIndexOf('.');
            String shortTbl = dot >= 0 ? rawTbl.substring(dot + 1) : rawTbl;
            if (!shortTbl.isBlank()) {
                missingFromTables.add(shortTbl);
            }
        }

        Matcher joinsMatcher = FORBIDDEN_JOINS_BLOCK.matcher(diagnostic);
        while (joinsMatcher.find()) {
            for (String pred : joinsMatcher.group(1).split("\\|")) {
                String trimmed = pred.trim();
                if (!trimmed.isEmpty()) {
                    joins.add(trimmed);
                }
            }
        }
        return new DiagnosticConstraints(flatCols, joins, byTable, missingFromTables);
    }

    private String buildTableReachabilitySummary(
            Map<String, Set<String>> allowlistByTable,
            List<SchemaSnapshot.ForeignKeyInfo> relevantFks
    ) {
        Map<String, Set<String>> neighbors = new LinkedHashMap<>();
        for (String tableKey : allowlistByTable.keySet()) {
            String shortName = tableKey.contains(".") ? tableKey.substring(tableKey.indexOf('.') + 1) : tableKey;
            neighbors.put(shortName, new LinkedHashSet<>());
        }
        for (var fk : relevantFks) {
            String src = fk.sourceTable().toLowerCase(Locale.ROOT);
            String tgt = fk.targetTable().toLowerCase(Locale.ROOT);
            neighbors.computeIfAbsent(src, k -> new LinkedHashSet<>()).add(tgt);
            neighbors.computeIfAbsent(tgt, k -> new LinkedHashSet<>()).add(src);
        }
        return neighbors.entrySet().stream()
                .filter(e -> !e.getValue().isEmpty())
                .map(e -> e.getKey() + " <-> [" + String.join(", ", e.getValue()) + "]")
                .collect(Collectors.joining("\n"));
    }

    private String buildSharedKeyHints(Map<String, Set<String>> allowlistByTable) {
        Map<String, List<String>> tablesByKeyCol = new LinkedHashMap<>();
        for (var entry : allowlistByTable.entrySet()) {
            String table = entry.getKey();
            for (String col : entry.getValue()) {
                if (col.endsWith("_id")) {
                    tablesByKeyCol.computeIfAbsent(col, k -> new ArrayList<>()).add(table);
                }
            }
        }
        List<String> hints = new ArrayList<>();
        for (var entry : tablesByKeyCol.entrySet()) {
            List<String> tables = entry.getValue();
            if (tables.size() >= 2) {
                hints.add(entry.getKey() + " shared by " + String.join(", ", tables));
            }
        }
        return String.join("\n", hints);
    }

    private boolean hasColumnsInAllowlist(Map<String, Set<String>> allowlistByTable, String tableName) {
        String lower = tableName.toLowerCase(Locale.ROOT);
        for (var entry : allowlistByTable.entrySet()) {
            String key = entry.getKey();
            if ((key.equals(lower) || key.endsWith("." + lower))
                    && entry.getValue() != null
                    && !entry.getValue().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private String buildAbsenceSummary(Map<String, Set<String>> allowlistByTable, ResolvedAnalyticalRequest resolved) {
        Set<String> requestedCols = new LinkedHashSet<>();
        for (var b : resolved.dimensions()) {
            if (b.column() != null && !b.column().isBlank()) requestedCols.add(b.column().toLowerCase(Locale.ROOT));
        }
        for (var b : resolved.measures()) {
            if (b.column() != null && !b.column().isBlank()) requestedCols.add(b.column().toLowerCase(Locale.ROOT));
        }
        if (requestedCols.isEmpty()) return "";

        List<String> lines = new ArrayList<>();
        for (var entry : allowlistByTable.entrySet()) {
            Set<String> cols = entry.getValue();
            List<String> missing = requestedCols.stream().filter(c -> !cols.contains(c)).toList();
            if (!missing.isEmpty() && missing.size() < requestedCols.size()) {
                lines.add(entry.getKey() + " lacks [" + String.join(", ", missing) + "]");
            }
        }
        return String.join("\n", lines);
    }

    private boolean hasTable(Map<String, Set<String>> allowlistByTable, String tableName) {
        String lower = tableName.toLowerCase(Locale.ROOT);
        return allowlistByTable.keySet().stream().anyMatch(k -> k.endsWith("." + lower) || k.equals(lower));
    }

    private String formatMetricGuidance(ResolvedAnalyticalRequest resolved, String question) {
        String guidance = metricRegistry.promptGuidance(
                resolved.connectionId(), resolved.schemaFingerprint(), question
        );
        return (guidance == null || guidance.isBlank()) ? "" : "\n" + guidance;
    }

    private String normalizeTableKey(String schema, String table) {
        String t = table == null ? "" : table.toLowerCase(Locale.ROOT).trim();
        if (schema == null || schema.isBlank()) return t;
        return schema.toLowerCase(Locale.ROOT).trim() + "." + t;
    }

    private String dialectDateArithmeticRule(String dialect) {
        String d = dialect == null ? "" : dialect.toLowerCase(Locale.ROOT);
        if (d.contains("postgres")) {
            return "In PostgreSQL, subtracting two DATE columns returns an INTEGER (days), not an INTERVAL. "
                    + "Compare DATE columns against CURRENT_DATE +/- INTERVAL 'N days' or compare (date_col - CURRENT_DATE) against an integer.";
        }
        return "Match date arithmetic operand types to the target SQL dialect.";
    }

    private Set<String> collectRelevantTables(
            SchemaSnapshot schema,
            ResolvedAnalyticalRequest resolved,
            SchemaGraphService.SchemaGraph graph
    ) {
        Set<String> boundTables = new LinkedHashSet<>();
        for (var b : resolved.dimensions()) {
            if (b.table() != null && !b.table().isBlank()) boundTables.add(b.table().toLowerCase(Locale.ROOT));
        }
        for (var b : resolved.measures()) {
            if (b.table() != null && !b.table().isBlank()) boundTables.add(b.table().toLowerCase(Locale.ROOT));
        }
        for (var f : resolved.filters()) {
            String colTable = resolveFilterTable(resolved, f.dimensionTerm());
            if (colTable != null) boundTables.add(colTable.toLowerCase(Locale.ROOT));
        }
        if (boundTables.isEmpty()) return boundTables;
        if (graph != null && !graph.adjacency().isEmpty()) {
            return graph.reachableTables(boundTables, 2);
        }
        Set<String> relevant = new LinkedHashSet<>(boundTables);
        if (schema.foreignKeys() != null) {
            for (var fk : schema.foreignKeys()) {
                String src = fk.sourceTable() == null ? "" : fk.sourceTable().toLowerCase(Locale.ROOT);
                String tgt = fk.targetTable() == null ? "" : fk.targetTable().toLowerCase(Locale.ROOT);
                if (!src.isBlank() && !tgt.isBlank() && (boundTables.contains(src) || boundTables.contains(tgt))) {
                    relevant.add(src);
                    relevant.add(tgt);
                }
            }
        }
        return relevant;
    }

    private String resolveFilterTable(ResolvedAnalyticalRequest resolved, String dimensionTerm) {
        if (dimensionTerm == null) return null;
        for (var d : resolved.dimensions()) {
            if (dimensionTerm.equalsIgnoreCase(d.businessTerm())) return d.table();
        }
        return null;
    }
}