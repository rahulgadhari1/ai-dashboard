package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@Slf4j
public class SpringAiSqlCandidateGenerator implements SqlCandidateGenerator {

    private final ChatClient chatClient;
    private final SchemaGraphService schemaGraphService;
    private final MetricRegistry metricRegistry;
    private final TemporalContractAdapter temporalContractAdapter;

    public SpringAiSqlCandidateGenerator(ChatClient chatClient) {
        this(chatClient, new SchemaGraphService(), new NoopMetricRegistry());
    }

    public SpringAiSqlCandidateGenerator(
            ChatClient chatClient,
            @Nullable SchemaGraphService schemaGraphService,
            @Nullable MetricRegistry metricRegistry
    ) {
        this.chatClient = chatClient;
        this.schemaGraphService = schemaGraphService == null ? new SchemaGraphService() : schemaGraphService;
        this.metricRegistry = metricRegistry == null ? new NoopMetricRegistry() : metricRegistry;
        this.temporalContractAdapter = new TemporalContractAdapter(new TemporalContractExtractor());
    }

    @Autowired
    public SpringAiSqlCandidateGenerator(
            ChatClient chatClient,
            @Nullable SchemaGraphService schemaGraphService,
            @Nullable ObjectProvider<MetricRegistry> metricRegistryProvider,
            @Nullable ObjectProvider<TemporalContractAdapter> temporalContractAdapterProvider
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
                || !schema.connectionId().equals(expressions.connectionId()))
            throw new IllegalArgumentException("Expression plan schema/connection mismatch");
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
        for (var b : resolved.dimensions()) if (b.table() != null) boundSources.add(b.table().toLowerCase(Locale.ROOT));
        for (var b : resolved.measures()) if (b.table() != null) boundSources.add(b.table().toLowerCase(Locale.ROOT));
        for (String from : boundSources) for (String to : boundSources) {
            if (!from.equals(to)) for (var edge : graph.shortestPath(from, to)) {
                relevantTables.add(edge.fromTable().toLowerCase(Locale.ROOT));
                relevantTables.add(edge.toTable().toLowerCase(Locale.ROOT));
            }
        }
        if (boundSources.size() > 1) {
            String anchor = boundSources.iterator().next();
            for (String target : boundSources) {
                if (!anchor.equals(target) && graph.shortestPath(anchor, target).isEmpty())
                    throw new IllegalArgumentException("No verified foreign-key path: " + anchor + " -> " + target);
            }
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
            Set<String> cols = new LinkedHashSet<>();
            if (t.columns() != null) {
                for (var c : t.columns()) {
                    if (c.name() == null || c.name().isBlank()) continue;
                    cols.add(c.name().toLowerCase(Locale.ROOT));
                }
            }
            allowlistByTable.put(tableKey, cols);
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

        String absenceSummary = buildAbsenceSummary(allowlistByTable, resolved);
        for (var binding : java.util.stream.Stream.concat(resolved.dimensions().stream(), resolved.measures().stream()).toList()) {
            if (binding.table() == null || binding.column() == null) continue;
            String key = normalizeTableKey(binding.schema(), binding.table());
            if (!allowlistByTable.containsKey(key) || !allowlistByTable.get(key).contains(binding.column().toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Verified binding absent from SQL context: " + key + "." + binding.column());
        }

        List<String> boundedExamples = ((diagnostic != null && !diagnostic.isBlank()) || examples == null)
                ? List.of()
                : examples.stream().limit(1).toList();

        String bucketDirective = temporalContract.requiresTimeBucketing()
                ? "Honor the requested time-series buckets in SEMANTIC_PLAN."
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
                - Every CTE must explicitly project every join key and output column referenced by outer queries.
                - Every alias referenced in SELECT/WHERE/GROUP BY/ORDER BY/ON MUST be explicitly declared in that SAME query block.
                - NEVER write scalar subqueries inside SELECT, WHERE, or BETWEEN predicates; express date windows and lookups via explicit CTEs and JOIN ... ON clauses.
                - Every cross-table JOIN MUST follow a verified ALLOWED_JOINS relationship. Matching column names alone are NOT evidence of a relationship. If no valid path exists, return UNRESOLVED.
                - Respect COLUMN_ABSENCE_NOTES: if a table lacks a requested column, aggregate that source at its own valid grain and bridge via a shared key in ALLOWED_JOINS.
                - Aggregate independent facts in separate CTEs at their compatible grain before joining.
                - Never compute a ratio with identical numerator and denominator (e.g. x / NULLIF(x, 0)).
                - Honor all VERIFIED DIMENSIONS, VERIFIED MEASURES, VERIFIED CALCULATIONS, FILTERS, TIME, RANKINGS, AGGREGATION GRAIN, and SORTING in SEMANTIC_PLAN.
                """ + bucketDirective + "\n"
                + (lookbackDirective.isBlank() ? "" : lookbackDirective + "\n")
                + dialectDateRule + "\n"
                + """
                Every non-aggregated column in a SELECT with GROUP BY must appear in GROUP BY (or use an aggregate/window function).
                Do NOT use window RANGE BETWEEN INTERVAL frames.
                For ranked or top-N queries, compute aggregates in one CTE, compute DENSE_RANK() or RANK() OVER (...) in a single ranking CTE, and filter/order in the outer query.
                Return UNRESOLVED when a required concept, calculation dependency, aggregation grain, or join path cannot be represented with ALLOWED_COLUMNS and ALLOWED_JOINS. Never guess a metric formula or attribution relationship.
                Return SQL only. No markdown code fences. No trailing semicolon.
                """;

        String userPrompt = "DIALECT: " + schema.dialect()
                + "\nALLOWED_TABLES: " + String.join(", ", allowlistByTable.keySet())
                + "\nALLOWED_COLUMNS:\n" + allowlistBlock
                + "\nALLOWED_JOINS:\n" + joinsSection
                + (absenceSummary.isBlank() ? "" : "\nCOLUMN_ABSENCE_NOTES:\n" + absenceSummary)
                + "\nSEMANTIC_PLAN:\n" + semanticPrompt
                + "\nAPPROVED_COMPILED_EXPRESSIONS (preserve exact formula semantics):\n"
                + expressions.sqlByTerm()
                + formatMetricGuidance(resolved, question)
                + (boundedExamples.isEmpty() ? "" : "\nAPPROVED_EXAMPLE:\n" + boundedExamples)
                + "\nQUESTION:\n" + question
                + (diagnostic == null || diagnostic.isBlank() ? "" : "\nREPAIR_CONSTRAINTS:\n" + diagnostic);

        log.info("Sending SQL prompt to LLM. connection={}, fingerprint={}, tables={}/{}, question='{}'",
                resolved.connectionId(), resolved.schemaFingerprint(),
                tablesToInclude.size(), schema.tables().size(), question);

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
            throw new IllegalStateException("SQL candidate generation returned UNRESOLVED");
        }

        log.info("SQL candidate ready for connection={}, length={}", resolved.connectionId(), cleaned.length());
        return cleaned;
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

        List<String> lines = new java.util.ArrayList<>();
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
