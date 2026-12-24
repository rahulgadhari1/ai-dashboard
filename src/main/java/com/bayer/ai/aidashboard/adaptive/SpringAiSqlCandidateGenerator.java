package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Component
@Slf4j
@RequiredArgsConstructor
public class SpringAiSqlCandidateGenerator implements SqlCandidateGenerator {
    private final ChatClient chatClient;

    @Override
    public String generate(String question, SchemaSnapshot schema,
                           List<SemanticCatalogService.Mapping> mappings, List<String> examples, String diagnostic) {
        throw new UnsupportedOperationException("Use generateResolved with verified semantic bindings");
    }

    @Override
    public String generateResolved(String question, SchemaSnapshot schema,
                                   ResolvedAnalyticalRequest resolved, String semanticPrompt,
                                   List<String> examples, String diagnostic) {
        if (resolved.needsClarification()
                || !schema.fingerprint().equals(resolved.schemaFingerprint())
                || !schema.connectionId().equals(resolved.connectionId())) {
            throw new IllegalArgumentException("Semantic bindings unresolved or schema changed");
        }

        Set<String> relevantTables = collectRelevantTables(schema, resolved);
        List<SchemaSnapshot.TableInfo> tablesToInclude = relevantTables.isEmpty()
                ? schema.tables()
                : schema.tables().stream()
                .filter(t -> t.name() != null && relevantTables.contains(t.name().toLowerCase(Locale.ROOT)))
                .toList();
        if (tablesToInclude.isEmpty()) {
            tablesToInclude = schema.tables();
        }

        StringBuilder catalog = new StringBuilder();
        for (var t : tablesToInclude) {
            catalog.append(t.schema() == null ? "" : t.schema() + ".")
                    .append(t.name())
                    .append(" (");
            for (var c : t.columns()) {
                catalog.append(c.name()).append(':').append(c.jdbcType()).append(", ");
            }
            catalog.append(")\n");
        }

        List<SchemaSnapshot.ForeignKeyInfo> relevantFks = relevantTables.isEmpty() || schema.foreignKeys() == null
                ? schema.foreignKeys()
                : schema.foreignKeys().stream()
                .filter(fk -> fk.sourceTable() != null && fk.targetTable() != null
                        && relevantTables.contains(fk.sourceTable().toLowerCase(Locale.ROOT))
                        && relevantTables.contains(fk.targetTable().toLowerCase(Locale.ROOT)))
                .toList();

        String systemPrompt = """
                Generate exactly one read-only SELECT statement for the supplied database dialect.
                Use only tables, columns, and foreign keys present in SCHEMA and FOREIGN KEYS.
                Honor all VERIFIED DIMENSIONS, VERIFIED MEASURES, VERIFIED CALCULATIONS, FILTERS, TIME, RANKINGS, AGGREGATION GRAIN, and SORTING in SEMANTIC PLAN.
                When TIME is empty, do NOT add DATE_TRUNC, EXTRACT, date_part, strftime, to_char, or time columns to SELECT or GROUP BY.
                Do NOT join extra tables beyond those needed for VERIFIED DIMENSIONS, VERIFIED MEASURES, FILTERS, and their direct foreign-key bridges.
                For ranked or top-N queries, compute all aggregates in one CTE, compute DENSE_RANK() or RANK() OVER (...) in a single ranking CTE that projects every rank alias alongside the grain and measure columns, and filter/order on those aliases in the outer query. Never put window functions in WHERE or reference a rank alias outside its defining CTE.
                Aggregate independent facts at compatible grains before joining across tables.
                Ratios must divide aggregated numerator by aggregated denominator, with zero protection (e.g. NULLIF(..., 0)).
                For contribution, share, or percentage-of-total questions, compute each group's share against the overall total across all rows using a window sum or total subquery/CTE (e.g. 100.0 * agg_val / NULLIF(SUM(agg_val) OVER (), 0)), and never divide a grouped aggregate by the same grouped aggregate.
                Only return UNRESOLVED if a required measure or core entity is completely missing from SCHEMA or cannot be joined.
                Return SQL only. No markdown code fences. No trailing semicolon.
                """;

        String lowerQuestion = question == null ? "" : question.toLowerCase(Locale.ROOT);
        String extraHint = (lowerQuestion.contains("contribut") || lowerQuestion.contains("share") || lowerQuestion.contains("percent"))
                ? "\nCONTRIBUTION HINT: Include a percentage share column relative to the grand total across all groups (never agg / agg within the same group)."
                : "";

        String userPrompt = "DIALECT: " + schema.dialect()
                + "\nSCHEMA:\n" + catalog
                + "\nFOREIGN KEYS:\n" + relevantFks
                + "\nSEMANTIC PLAN:\n" + semanticPrompt
                + extraHint
                + (examples == null || examples.isEmpty() ? "" : "\nAPPROVED SQL EXAMPLES:\n" + examples)
                + "\nQUESTION:\n" + question
                + "\nPREVIOUS VALIDATION ERROR:\n" + (diagnostic == null ? "" : diagnostic);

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
            log.error("SQL candidate generation returned an empty response. connection={}, fingerprint={}",
                    resolved.connectionId(), resolved.schemaFingerprint());
            throw new IllegalStateException("SQL candidate generation returned an empty response");
        }

        String cleaned = response.trim()
                .replaceFirst("(?is)^```(?:sql)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .trim();

        if ("UNRESOLVED".equalsIgnoreCase(cleaned)) {
            log.warn("SQL candidate generation returned UNRESOLVED. connection={}, fingerprint={}, measures={}, dimensions={}",
                    resolved.connectionId(), resolved.schemaFingerprint(), resolved.measures(), resolved.dimensions());
            throw new IllegalStateException("SQL candidate generation returned UNRESOLVED");
        }

        log.info("SQL candidate ready for connection={}, length={}", resolved.connectionId(), cleaned.length());
        return cleaned;
    }

    private Set<String> collectRelevantTables(SchemaSnapshot schema, ResolvedAnalyticalRequest resolved) {
        Set<String> boundTables = new LinkedHashSet<>();
        for (var b : resolved.dimensions()) {
            if (b.table() != null && !b.table().isBlank()) boundTables.add(b.table().toLowerCase(Locale.ROOT));
        }
        for (var b : resolved.measures()) {
            if (b.table() != null && !b.table().isBlank()) boundTables.add(b.table().toLowerCase(Locale.ROOT));
        }
        if (boundTables.isEmpty() || schema.foreignKeys() == null) {
            return boundTables;
        }
        Set<String> relevant = new LinkedHashSet<>(boundTables);
        for (var fk : schema.foreignKeys()) {
            String src = fk.sourceTable() == null ? "" : fk.sourceTable().toLowerCase(Locale.ROOT);
            String tgt = fk.targetTable() == null ? "" : fk.targetTable().toLowerCase(Locale.ROOT);
            if (!src.isBlank() && !tgt.isBlank() && boundTables.contains(src) && boundTables.contains(tgt)) {
                relevant.add(src);
                relevant.add(tgt);
            }
        }
        return relevant;
    }
}