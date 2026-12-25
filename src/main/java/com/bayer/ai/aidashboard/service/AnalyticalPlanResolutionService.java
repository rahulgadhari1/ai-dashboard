package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.SchemaKnowledgeService;
import com.bayer.ai.aidashboard.adaptive.SchemaSnapshot;
import com.bayer.ai.aidashboard.adaptive.SemanticCatalogService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class AnalyticalPlanResolutionService {
    private final SchemaMetadataService legacy;
    private final SchemaKnowledgeService knowledge;
    private final SemanticCatalogService semantics;

    @Value("${dashboard.adaptive.default-connection:default}")
    private String defaultConnection;

    private static final Set<String> STOP = Set.of(
            "total", "sum", "count", "number", "amount", "value", "metric", "measure",
            "rank", "ranking", "ranked", "top", "bottom", "all", "each", "every",
            "within", "the", "for", "and", "by"
    );

    public AnalyticalPlan resolve(AnalyticalPlan plan) {
        return resolve(defaultConnection, plan);
    }

    public AnalyticalPlan resolve(String connectionId, AnalyticalPlan plan) {
        Objects.requireNonNull(plan, "plan");
        if (plan.needsClarification() || !plan.ranking()) {
            return plan;
        }

        SchemaSnapshot snapshot = knowledge.current(connectionId);
        Set<String> words = tokens(plan.originalQuestion());
        Map<String, Set<String>> matches = new LinkedHashMap<>();

        List<SemanticCatalogService.Mapping> approved = semantics.approved(connectionId, snapshot.fingerprint());
        for (var mapping : approved) {
            Set<String> termTokens = tokens(mapping.term());
            if (termTokens.isEmpty() || !words.containsAll(termTokens)) {
                continue;
            }
            boolean valid = snapshot.tables().stream().anyMatch(t ->
                    Objects.equals(t.schema(), mapping.schema())
                            && t.name().equals(mapping.table())
                            && t.columns().stream().anyMatch(c -> c.name().equals(mapping.column())));
            if (valid) {
                matches.computeIfAbsent(mapping.column(), k -> new TreeSet<>()).add(mapping.table());
            }
        }

        if (matches.isEmpty()) {
            for (var table : snapshot.tables()) {
                for (var column : table.columns()) {
                    String type = column.jdbcType() == null ? "" : column.jdbcType().toLowerCase(Locale.ROOT);
                    if (!type.matches(".*(int|numeric|decimal|double|float|real|money).*")) {
                        continue;
                    }
                    Set<String> ct = tokens(column.name());
                    if (!ct.isEmpty() && words.containsAll(ct)) {
                        matches.computeIfAbsent(column.name(), k -> new TreeSet<>()).add(table.name());
                    }
                }
            }
        }

        if (matches.isEmpty()) {
            return clarify(plan, "Which measure should be used for ranking? Please specify its source.");
        }
        if (matches.values().stream().anyMatch(x -> x.size() != 1)) {
            return clarify(plan, "Ranking measure has multiple possible sources. Please specify the source.");
        }

        String partition = "";
        if (plan.partitioned()) {
            Set<String> dimensions = new TreeSet<>();
            for (var table : snapshot.tables()) {
                for (var col : table.columns()) {
                    String type = col.jdbcType() == null ? "" : col.jdbcType().toLowerCase(Locale.ROOT);
                    boolean isNumeric = type.matches(".*(int|numeric|decimal|double|float|real|money).*");
                    if (isNumeric) {
                        continue;
                    }
                    Set<String> ct = tokens(col.name());
                    if (!ct.isEmpty() && words.containsAll(ct) && !matches.containsKey(col.name())) {
                        dimensions.add(table.name() + "." + col.name());
                    }
                }
            }
            if (dimensions.size() != 1) {
                return clarify(plan, "Which grouping dimension should be used for ranking?");
            }
            partition = dimensions.iterator().next();
        }

        List<AnalyticalPlan.RankingRequirement> rankings = new ArrayList<>();
        for (var entry : matches.entrySet()) {
            rankings.add(new AnalyticalPlan.RankingRequirement(
                    entry.getValue().iterator().next() + "." + entry.getKey(),
                    "DESC",
                    partition,
                    plan.quartiles() ? "NTILE(4)" : plan.halves() ? "NTILE(2)" : "DENSE_RANK"
            ));
        }

        return new AnalyticalPlan(
                plan.originalQuestion(),
                plan.ranking(),
                plan.quartiles(),
                plan.halves(),
                plan.partitioned(),
                plan.flagAll(),
                plan.allEntities(),
                plan.buckets(),
                plan.invariants(),
                List.copyOf(rankings),
                false,
                null
        );
    }

    private AnalyticalPlan clarify(AnalyticalPlan p, String question) {
        return new AnalyticalPlan(
                p.originalQuestion(),
                p.ranking(),
                p.quartiles(),
                p.halves(),
                p.partitioned(),
                p.flagAll(),
                p.allEntities(),
                p.buckets(),
                p.invariants(),
                List.of(),
                true,
                question
        );
    }

    private Set<String> tokens(String text) {
        Set<String> result = new LinkedHashSet<>();
        if (text == null) {
            return result;
        }
        for (String word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (word.length() < 2 || STOP.contains(word)) {
                continue;
            }
            if (word.endsWith("ies") && word.length() > 4) {
                word = word.substring(0, word.length() - 3) + "y";
            } else if (word.endsWith("s") && !word.endsWith("ss") && word.length() > 3) {
                word = word.substring(0, word.length() - 1);
            }
            result.add(word);
        }
        return result;
    }
}
