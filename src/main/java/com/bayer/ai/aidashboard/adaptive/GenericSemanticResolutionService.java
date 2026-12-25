package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class GenericSemanticResolutionService {

    private static final Set<String> TEMPORAL_TRIGGERS = Set.of(
            "time", "date", "month", "monthly", "year", "yearly",
            "quarter", "quarterly", "week", "weekly", "day", "daily", "period", "trend"
    );

    private static final Set<String> TEMPORAL_DIMENSION_WORDS = Set.of(
            "date", "time", "month", "year", "quarter", "week", "day", "timestamp"
    );

    private static final Set<String> RATIO_TRIGGERS = Set.of(
            "ratio", "rate", "return", "roas", "roi", "ctr", "efficiency"
    );

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AnalyticalRequirementExtractionService requirementExtractor;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GenericExpressionResolutionService expressionResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher expressionEvents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SemanticDefinitionReconciliationService reconciliation;

    private final SchemaKnowledgeService knowledge;
    private final SemanticDefinitionRepository definitions;

    public ResolvedAnalyticalRequest resolve(
            String connectionId,
            String question
    ) {
        if (question == null || question.isBlank()) {
            log.warn("Semantic resolution rejected blank question for connection={}", connectionId);
            throw new IllegalArgumentException("Question required");
        }

        SchemaSnapshot snapshot = knowledge.current(connectionId);
        log.info("Resolving semantic concepts. connection={}, fingerprint={}, question='{}'",
                connectionId, snapshot.fingerprint(), question);

        if (reconciliation != null) {
            try { reconciliation.reconcile(connectionId); }
            catch (RuntimeException ex) { log.warn("Semantic reconciliation failed: {}",ex.getMessage()); }
        }
        List<SemanticDefinitionRepository.Definition> approved =
                definitions.approved(
                        connectionId,
                        snapshot.fingerprint()
                );
        log.debug("Loaded {} approved semantic definitions for connection={}, fingerprint={}",
                approved == null ? 0 : approved.size(), connectionId, snapshot.fingerprint());

        Set<String> questionTokens = canonicalTokens(question);
        String normalizedQuestion = " " + normalize(question) + " ";

        List<ResolvedAnalyticalRequest.Binding> dimensions = new ArrayList<>();
        List<ResolvedAnalyticalRequest.Binding> measures = new ArrayList<>();
        List<ResolvedAnalyticalRequest.Calculation> calculations = new ArrayList<>();
        Set<String> unresolved = new LinkedHashSet<>();

        if (approved != null && !approved.isEmpty()) {
            Map<String, List<SemanticDefinitionRepository.Definition>> matches = new LinkedHashMap<>();

            for (var definition : approved) {
                String normalizedTerm = normalize(definition.term());
                if (normalizedTerm.isBlank()) {
                    continue;
                }

                if (matchesTerm(normalizedQuestion, questionTokens, normalizedTerm)) {
                    matches.computeIfAbsent(
                            normalizedTerm,
                            ignored -> new ArrayList<>()
                    ).add(definition);
                }
            }

            boolean hasTemporalMatch = matches.keySet().stream()
                    .anyMatch(term -> singularTokens(term).stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains));
            boolean questionWantsTime = questionTokens.stream().anyMatch(TEMPORAL_TRIGGERS::contains);

            if (!hasTemporalMatch && questionWantsTime) {
                Map<String, List<SemanticDefinitionRepository.Definition>> temporalCandidates = new LinkedHashMap<>();
                for (var definition : approved) {
                    if (!"DIMENSION".equalsIgnoreCase(definition.kind())) {
                        continue;
                    }
                    String normalizedTerm = normalize(definition.term());
                    String normalizedCol = normalize(definition.column());
                    boolean isTemporal = singularTokens(normalizedTerm).stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains)
                            || singularTokens(normalizedCol).stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains);
                    if (isTemporal && !normalizedTerm.isBlank()) {
                        temporalCandidates.computeIfAbsent(normalizedTerm, ignored -> new ArrayList<>()).add(definition);
                    }
                }
                if (temporalCandidates.size() == 1) {
                    var entry = temporalCandidates.entrySet().iterator().next();
                    if (entry.getValue().size() == 1) {
                        matches.putIfAbsent(entry.getKey(), entry.getValue());
                        log.debug("Auto-selected unique temporal dimension '{}' for temporal question", entry.getKey());
                    }
                }
            }

            log.debug("Matched {} candidate semantic terms for question='{}': {}",
                    matches.size(), question, matches.keySet());

            Set<String> measureTables = new LinkedHashSet<>();
            for (var definition : approved) {
                if ("MEASURE".equalsIgnoreCase(definition.kind())) {
                    String normalizedTerm = normalize(definition.term());
                    if (!normalizedTerm.isBlank() && matchesTerm(normalizedQuestion, questionTokens, normalizedTerm)) {
                        if (definition.table() != null) {
                            measureTables.add(definition.table().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }

            List<String> matchedTerms = new ArrayList<>(matches.keySet());
            matchedTerms.sort(Comparator.comparingInt(String::length).reversed());

            for (String term : matchedTerms) {
                List<SemanticDefinitionRepository.Definition> candidates = matches.get(term);

                SemanticDefinitionRepository.Definition definition;
                if (candidates.size() == 1) {
                    definition = candidates.get(0);
                } else {
                    definition = disambiguateByForeignKey(snapshot, measureTables, candidates);
                    if (definition == null) {
                        log.warn("Ambiguous semantic definition for term='{}', candidateCount={}",
                                term, candidates.size());
                        unresolved.add("Ambiguous semantic definition: " + term);
                        continue;
                    }
                    log.info("Disambiguated term='{}' to {}.{} via foreign key alignment",
                            term, definition.table(), definition.column());
                }

                String kind = definition.kind() == null
                        ? ""
                        : definition.kind().toUpperCase(Locale.ROOT);

                if ("RATIO".equals(kind)) {
                    if (definition.numerator() == null || definition.denominator() == null) {
                        log.warn("Ratio definition missing dependencies for term='{}'", definition.term());
                        unresolved.add(definition.term() + " (missing ratio dependencies)");
                        continue;
                    }

                    calculations.add(
                            new ResolvedAnalyticalRequest.Calculation(
                                    definition.term(),
                                    "DIVIDE",
                                    definition.numerator(),
                                    definition.denominator(),
                                    "NULL"
                            )
                    );
                    continue;
                }

                if (!kind.equals("DIMENSION") && !kind.equals("MEASURE")) {
                    log.warn("Unsupported semantic definition kind='{}' for term='{}'",
                            kind, definition.term());
                    unresolved.add(definition.term() + " (unsupported kind)");
                    continue;
                }

                Optional<SchemaSnapshot.TableInfo> table = snapshot.tables()
                        .stream()
                        .filter(t -> Objects.equals(t.schema(), definition.schema())
                                && Objects.equals(t.name(), definition.table()))
                        .findFirst();

                if (table.isEmpty()) {
                    log.warn("Source table missing for term='{}', schema={}, table={}",
                            definition.term(), definition.schema(), definition.table());
                    unresolved.add(definition.term() + " (source table missing)");
                    continue;
                }

                Optional<SchemaSnapshot.ColumnInfo> column = table.get()
                        .columns()
                        .stream()
                        .filter(c -> Objects.equals(c.name(), definition.column()))
                        .findFirst();

                if (column.isEmpty()) {
                    log.warn("Source column missing for term='{}', table={}, column={}",
                            definition.term(), definition.table(), definition.column());
                    unresolved.add(definition.term() + " (source column missing)");
                    continue;
                }

                var binding = new ResolvedAnalyticalRequest.Binding(
                        definition.term(),
                        definition.schema(),
                        definition.table(),
                        definition.column(),
                        column.get().jdbcType(),
                        kind,
                        definition.aggregation()
                );

                if ("DIMENSION".equals(kind)) {
                    addUniqueBinding(dimensions, binding);
                } else {
                    addUniqueBinding(measures, binding);
                }
            }

            if (!measures.isEmpty() && dimensions.isEmpty()) {
                Set<String> measureTablesForFallback = new LinkedHashSet<>();
                for (var m : measures) {
                    if (m.table() != null) {
                        measureTablesForFallback.add(m.table().toLowerCase(Locale.ROOT));
                    }
                }
                Set<String> reachable = reachableTables(snapshot, measureTablesForFallback);
                for (String token : questionTokens) {
                    if (token.length() < 3 || TEMPORAL_TRIGGERS.contains(token)) {
                        continue;
                    }
                    findUniqueDimensionColumnBinding(snapshot, reachable, measures, token)
                            .ifPresent(match -> {
                                addUniqueBinding(dimensions, match);
                                log.info("Generic fallback bound dimension '{}' -> {}.{}",
                                        token, match.table(), match.column());
                            });
                }
            }

            // Approved formula dependencies are mandatory even when their names
            // are not explicitly mentioned in the natural-language question.
            for (var calculation : calculations) {
                for (String dependency : List.of(calculation.numeratorTerm(), calculation.denominatorTerm())) {
                    if (dependency == null || dependency.isBlank()) continue;
                    boolean alreadyBound = measures.stream().anyMatch(m ->
                            normalize(m.businessTerm()).equals(normalize(dependency)));
                    if (alreadyBound) continue;
                    List<SemanticDefinitionRepository.Definition> candidates = approved.stream()
                            .filter(d -> "MEASURE".equalsIgnoreCase(d.kind()))
                            .filter(d -> normalize(d.term()).equals(normalize(dependency)))
                            .toList();
                    if (candidates.size() != 1) {
                        unresolved.add("Missing or ambiguous approved measure dependency: " + dependency);
                        continue;
                    }
                    var definition = candidates.get(0);
                    var table = snapshot.tables().stream()
                            .filter(t -> Objects.equals(t.schema(), definition.schema())
                                    && Objects.equals(t.name(), definition.table()))
                            .findFirst();
                    if (table.isEmpty() || table.get().columns() == null) {
                        unresolved.add("Missing source table for dependency: " + dependency);
                        continue;
                    }
                    var column = table.get().columns().stream()
                            .filter(c -> Objects.equals(c.name(), definition.column())).findFirst();
                    if (column.isEmpty()) {
                        unresolved.add("Missing source column for dependency: " + dependency);
                        continue;
                    }
                    addUniqueBinding(measures, new ResolvedAnalyticalRequest.Binding(
                            definition.term(), definition.schema(), definition.table(), definition.column(),
                            column.get().jdbcType(), "MEASURE", definition.aggregation()));
                }
            }
            Set<String> measureTerms = new HashSet<>();
            for (var measure : measures) {
                measureTerms.add(normalize(measure.businessTerm()));
            }

            for (var calculation : calculations) {
                if (!measureTerms.contains(normalize(calculation.numeratorTerm()))
                        || !measureTerms.contains(normalize(calculation.denominatorTerm()))) {
                    log.warn("Unresolved ratio dependencies for calculation='{}'",
                            calculation.businessTerm());
                    unresolved.add(calculation.businessTerm() + " (unresolved ratio dependencies)");
                }
            }
        } else {
            log.info("No approved semantic definitions found; deriving schema-agnostic bindings from snapshot for connection={}",
                    connectionId);
            deriveFromSnapshot(snapshot, dimensions, measures);
        }

        if (dimensions.isEmpty() && measures.isEmpty() && calculations.isEmpty()) {
            log.warn("No semantic concepts resolved for connection={}, question='{}'",
                    connectionId, question);
            unresolved.add("No approved semantic concepts matched this question");
        }

        // Reconcile the full user request against actual resolved bindings.
        // Never infer a formula from similarly named measures.
        if (requirementExtractor != null) {
            try {
                List<String> catalogTerms = approved == null ? List.of() : approved.stream()
                        .map(SemanticDefinitionRepository.Definition::term)
                        .filter(Objects::nonNull).distinct().toList();
                var requirements = requirementExtractor.extract(question, catalogTerms);
                for (String required : requirements.dimensions()) {
                    if (!hasExactTerm(dimensions, required))
                        unresolved.add("Unresolved dimension: " + required);
                }
                Set<String> expressionTerms = new LinkedHashSet<>(requirements.calculations());
                // Derived quantities can be described as measures by the extractor.
                for (String required : requirements.measures()) {
                    if (!hasExactTerm(measures, required)) expressionTerms.add(required);
                }
                Set<String> approvedExpressions = new LinkedHashSet<>();
                if (expressionResolver != null && !expressionTerms.isEmpty()) {
                    var result = expressionResolver.resolve(connectionId, snapshot.fingerprint(),
                            expressionTerms, measures);
                    approvedExpressions.addAll(result.resolved().keySet());
                }
                Set<String> missingExpressions = new LinkedHashSet<>(expressionTerms);
                missingExpressions.removeAll(approvedExpressions);
                if (expressionEvents != null && !missingExpressions.isEmpty()) {
                    try {
                        expressionEvents.publishEvent(new GenericExpressionBootstrapRunner.MissingExpressions(
                                connectionId, snapshot.fingerprint(), List.copyOf(missingExpressions)));
                        log.info("Expression bootstrap requested for {} unresolved concepts", missingExpressions.size());
                    } catch (RuntimeException bootstrapFailure) {
                        log.warn("Expression bootstrap event failed: {}", bootstrapFailure.getMessage());
                    }
                }
                for (String required : requirements.measures()) {
                    if (!hasExactTerm(measures, required) && !hasCalculation(calculations, required)
                            && !approvedExpressions.contains(required))
                        unresolved.add("Unresolved measure: " + required);
                }
                for (String required : requirements.calculations()) {
                    if (!hasCalculation(calculations, required) && !approvedExpressions.contains(required))
                        unresolved.add("Unresolved calculation (approved expression required): " + required);
                }
            } catch (RuntimeException ex) {
                log.warn("Requirement extraction unavailable: {}", ex.getMessage());
                unresolved.add("Unable to verify complete analytical requirements");
            }
        } else {
            unresolved.add("Analytical requirement extractor not configured");
        }
        boolean clarification = !unresolved.isEmpty();
        for (var calculation : calculations) {
            calculation.asExpression();
        }
        log.info("Semantic resolution complete. connection={}, dimensions={}, measures={}, calculations={}, clarification={}, unresolved={}",
                connectionId, dimensions.size(), measures.size(), calculations.size(), clarification, unresolved);

        return new ResolvedAnalyticalRequest(
                connectionId,
                snapshot.fingerprint(),
                question,
                dimensions,
                measures,
                calculations,
                new ArrayList<>(unresolved),
                clarification,
                clarification
                        ? "Please clarify or approve these analytical concepts: "
                        + String.join("; ", unresolved)
                        : null
        );
    }

    private boolean hasExactTerm(List<ResolvedAnalyticalRequest.Binding> bindings, String required) {
        String expected = normalize(required);
        return bindings.stream().anyMatch(b -> expected.equals(normalize(b.businessTerm())));
    }

    private boolean hasCalculation(List<ResolvedAnalyticalRequest.Calculation> calculations, String required) {
        String expected = normalize(required);
        return calculations.stream().anyMatch(c -> expected.equals(normalize(c.businessTerm())));
    }

    private void addUniqueBinding(
            List<ResolvedAnalyticalRequest.Binding> target,
            ResolvedAnalyticalRequest.Binding candidate
    ) {
        boolean exists = target.stream().anyMatch(b ->
                Objects.equals(b.schema(), candidate.schema())
                        && Objects.equals(b.table(), candidate.table())
                        && Objects.equals(b.column(), candidate.column()));
        if (!exists) {
            target.add(candidate);
        }
    }

    private void deriveFromSnapshot(
            SchemaSnapshot snapshot,
            List<ResolvedAnalyticalRequest.Binding> dimensions,
            List<ResolvedAnalyticalRequest.Binding> measures
    ) {
        if (snapshot.tables() == null) {
            return;
        }
        for (SchemaSnapshot.TableInfo table : snapshot.tables()) {
            for (SchemaSnapshot.ColumnInfo col : table.columns()) {
                String term = col.name().replace('_', ' ').trim();
                if (term.isBlank()) {
                    continue;
                }
                String type = col.jdbcType() == null ? "" : col.jdbcType().toLowerCase(Locale.ROOT);
                String lowerCol = col.name().toLowerCase(Locale.ROOT);
                boolean isId = lowerCol.equals("id") || lowerCol.endsWith("_id") || lowerCol.endsWith("_key");
                boolean isNumeric = type.matches(".*(int|numeric|decimal|double|float|real|money).*");
                boolean isDateOrTime = type.contains("date") || type.contains("time")
                        || lowerCol.contains("date") || lowerCol.contains("month")
                        || lowerCol.contains("year") || lowerCol.contains("time");

                String kind = (!isId && isNumeric && !isDateOrTime) ? "MEASURE" : "DIMENSION";
                String agg = "MEASURE".equals(kind) ? "SUM" : null;

                var binding = new ResolvedAnalyticalRequest.Binding(
                        term,
                        table.schema(),
                        table.name(),
                        col.name(),
                        col.jdbcType(),
                        kind,
                        agg
                );

                if ("MEASURE".equals(kind)) {
                    addUniqueBinding(measures, binding);
                } else {
                    addUniqueBinding(dimensions, binding);
                }
            }
        }
    }

    private Optional<ResolvedAnalyticalRequest.Binding> findUniqueDimensionColumnBinding(
            SchemaSnapshot snapshot,
            Set<String> reachableTables,
            List<ResolvedAnalyticalRequest.Binding> measures,
            String singularToken
    ) {
        if (snapshot.tables() == null || snapshot.tables().isEmpty()) {
            return Optional.empty();
        }
        List<ResolvedAnalyticalRequest.Binding> matches = new ArrayList<>();
        for (var table : snapshot.tables()) {
            if (table.name() == null || table.name().isBlank()) {
                continue;
            }
            String tableLower = table.name().toLowerCase(Locale.ROOT);
            if (!reachableTables.isEmpty() && !reachableTables.contains(tableLower)) {
                continue;
            }
            if (table.columns() == null) {
                continue;
            }
            for (var col : table.columns()) {
                if (col.name() == null || col.name().isBlank()) {
                    continue;
                }
                String lowerCol = col.name().toLowerCase(Locale.ROOT);
                if (lowerCol.equals("id") || lowerCol.endsWith("_id") || lowerCol.endsWith("_key")) {
                    continue;
                }
                String type = col.jdbcType() == null ? "" : col.jdbcType().toLowerCase(Locale.ROOT);
                if (type.matches(".*(int|numeric|decimal|double|float|real|money).*")) {
                    continue;
                }
                boolean isMeasure = measures.stream().anyMatch(m ->
                        Objects.equals(m.table(), table.name()) && Objects.equals(m.column(), col.name()));
                if (isMeasure) {
                    continue;
                }
                Set<String> colTokens = singularTokens(normalize(col.name()));
                if (colTokens.contains(singularToken)) {
                    matches.add(new ResolvedAnalyticalRequest.Binding(
                            col.name().replace('_', ' ').trim(),
                            table.schema(),
                            table.name(),
                            col.name(),
                            col.jdbcType(),
                            "DIMENSION",
                            null
                    ));
                }
            }
        }
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    private Set<String> reachableTables(SchemaSnapshot snapshot, Set<String> seedTables) {
        Set<String> reachable = new LinkedHashSet<>(seedTables);
        if (snapshot.foreignKeys() != null) {
            for (var fk : snapshot.foreignKeys()) {
                String src = fk.sourceTable() == null ? "" : fk.sourceTable().toLowerCase(Locale.ROOT);
                String tgt = fk.targetTable() == null ? "" : fk.targetTable().toLowerCase(Locale.ROOT);
                if (seedTables.contains(src) && !tgt.isBlank()) {
                    reachable.add(tgt);
                }
                if (seedTables.contains(tgt) && !src.isBlank()) {
                    reachable.add(src);
                }
            }
        }
        return reachable;
    }

    private SemanticDefinitionRepository.Definition disambiguateByForeignKey(
            SchemaSnapshot snapshot,
            Set<String> measureTables,
            List<SemanticDefinitionRepository.Definition> candidates
    ) {
        if (measureTables.isEmpty() || snapshot.foreignKeys() == null || snapshot.foreignKeys().isEmpty()) {
            return null;
        }

        Set<String> reachableTables = reachableTables(snapshot, measureTables);
        List<SemanticDefinitionRepository.Definition> directlyConnected = new ArrayList<>();
        for (var cand : candidates) {
            String candTable = cand.table() == null ? "" : cand.table().toLowerCase(Locale.ROOT);
            if (measureTables.contains(candTable) || reachableTables.contains(candTable)) {
                directlyConnected.add(cand);
            }
        }

        return directlyConnected.size() == 1 ? directlyConnected.get(0) : null;
    }

    private boolean matchesTerm(String normalizedQuestion, Set<String> questionTokens, String normalizedTerm) {
        if (normalizedQuestion.contains(" " + normalizedTerm + " ")) {
            return true;
        }
        Set<String> termTokens = singularTokens(normalizedTerm);
        return !termTokens.isEmpty() && questionTokens.containsAll(termTokens);
    }

    private Set<String> canonicalTokens(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String raw : normalize(text).split("\\s+")) {
            if (raw.isBlank()) {
                continue;
            }
            tokens.add(singularize(raw));
        }
        return tokens;
    }

    private Set<String> singularTokens(String normalized) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : normalized.split("\\s+")) {
            if (raw.isBlank()) {
                continue;
            }
            out.add(singularize(raw));
        }
        return out;
    }

    private String singularize(String word) {
        if (word.endsWith("ies") && word.length() > 4) {
            return word.substring(0, word.length() - 3) + "y";
        }
        if (word.endsWith("s") && !word.endsWith("ss") && word.length() > 3) {
            return word.substring(0, word.length() - 1);
        }
        return word;
    }

    private String normalize(String value) {
        if (value == null) {
            return "";
        }
        return value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ")
                .trim();
    }
}
