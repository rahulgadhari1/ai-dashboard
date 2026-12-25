package com.bayer.ai.aidashboard.adaptive;

import com.bayer.ai.aidashboard.model.DiscoveryResult;
import com.bayer.ai.aidashboard.service.SourceDiscoveryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;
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
            "date", "time", "month", "year", "quarter", "week", "day", "timestamp", "period"
    );

    private static final Set<String> MATCH_STOP_WORDS = Set.of(
            "a", "an", "the", "of", "for", "in", "on", "at", "to", "by", "from", "with", "and", "or"
    );

    private static final Set<String> GENERIC_ENTITY_SUFFIXES = Set.of(
            "id", "name", "code", "key"
    );

    private static final Set<String> VALUE_AMOUNT_TOKENS = Set.of(
            "revenue", "sale", "sales", "amount", "value", "total"
    );

    private static final List<String> INTERNAL_TABLE_PREFIXES = List.of(
            "ai_", "flyway_", "liquibase_", "schema_migrations", "pg_"
    );

    @Value("${dashboard.adaptive.auto-approve-semantic-definitions:true}")
    private boolean autoApproveSemanticDefinitions;

    @Value("${dashboard.adaptive.auto-bind-ambiguous-by-discovery:true}")
    private boolean autoBindAmbiguousByDiscovery;

    @Autowired(required = false)
    @Nullable
    private SourceDiscoveryService sourceDiscoveryService;

    @Autowired(required = false)
    private AnalyticalRequirementExtractionService requirementExtractor;

    @Autowired(required = false)
    private GenericExpressionResolutionService expressionResolver;

    @Autowired(required = false)
    private ApplicationEventPublisher expressionEvents;

    @Autowired(required = false)
    private SemanticDefinitionReconciliationService reconciliation;

    @Autowired(required = false)
    @Nullable
    private SchemaGraphService schemaGraphService;

    private final SchemaKnowledgeService knowledge;
    private final SemanticDefinitionRepository definitions;

    public ResolvedAnalyticalRequest resolve(String connectionId, String question) {
        if (question == null || question.isBlank()) {
            log.warn("Semantic resolution rejected blank question for connection={}", connectionId);
            throw new IllegalArgumentException("Question required");
        }

        SchemaSnapshot snapshot = knowledge.current(connectionId);
        SchemaGraphService.SchemaGraph graph = schemaGraphService == null
                ? new SchemaGraphService().build(snapshot)
                : schemaGraphService.build(snapshot);

        log.info("Resolving semantic concepts. connection={}, fingerprint={}, question='{}'",
                connectionId, snapshot.fingerprint(), question);

        if (reconciliation != null) {
            try {
                reconciliation.reconcile(connectionId);
            } catch (RuntimeException ex) {
                log.warn("Semantic reconciliation failed: {}", ex.getMessage());
            }
        }

        List<SemanticDefinitionRepository.Definition> approved =
                definitions.approved(connectionId, snapshot.fingerprint());
        boolean fallbackMode = approved == null || approved.isEmpty();
        log.debug("Loaded {} approved semantic definitions for connection={}, fingerprint={} (fallbackMode={})",
                fallbackMode ? 0 : approved.size(), connectionId, snapshot.fingerprint(), fallbackMode);

        Set<String> discoveryTables = discoverTableNames(question);
        Set<String> questionTokens = canonicalTokens(question);
        String normalizedQuestion = normalize(question);
        String paddedQuestion = " " + normalizedQuestion + " ";

        List<ResolvedAnalyticalRequest.Binding> dimensions = new ArrayList<>();
        List<ResolvedAnalyticalRequest.Binding> measures = new ArrayList<>();
        List<ResolvedAnalyticalRequest.Calculation> calculations = new ArrayList<>();
        Set<String> unresolved = new LinkedHashSet<>();

        List<ResolvedAnalyticalRequest.Binding> catalogMeasures = buildValidCatalogMeasures(snapshot, approved);

        if (!fallbackMode) {
            Map<String, List<SemanticDefinitionRepository.Definition>> matches = new LinkedHashMap<>();

            for (var definition : approved) {
                String normalizedTerm = normalize(definition.term());
                if (normalizedTerm.isBlank()) continue;
                if (matchesTerm(normalizedQuestion, paddedQuestion, questionTokens, normalizedTerm)
                        || matchesColumnFallback(normalizedQuestion, paddedQuestion, questionTokens, definition)) {
                    matches.computeIfAbsent(normalizedTerm, ignored -> new ArrayList<>()).add(definition);
                }
            }

            boolean hasTemporalMatch = matches.keySet().stream()
                    .anyMatch(term -> singularTokens(term).stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains));
            boolean questionWantsTime = questionTokens.stream().anyMatch(TEMPORAL_TRIGGERS::contains);

            if (!hasTemporalMatch && questionWantsTime) {
                Map<String, List<SemanticDefinitionRepository.Definition>> temporalCandidates = new LinkedHashMap<>();
                for (var definition : approved) {
                    if (!"DIMENSION".equalsIgnoreCase(definition.kind())) continue;
                    String normalizedTerm = normalize(definition.term());
                    String normalizedCol = normalize(definition.column());
                    boolean isTemporal = singularTokens(normalizedTerm).stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains)
                            || singularTokens(normalizedCol).stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains);
                    if (isTemporal && !normalizedTerm.isBlank()) {
                        temporalCandidates.computeIfAbsent(normalizedTerm, ignored -> new ArrayList<>()).add(definition);
                    }
                }
                if (!temporalCandidates.isEmpty()) {
                    Set<String> contextTables = inferContextTables(snapshot, discoveryTables, questionTokens, approved);
                    SemanticDefinitionRepository.Definition bestTemporal = pickBestTemporalCandidate(
                            graph, snapshot, contextTables, temporalCandidates
                    );
                    if (bestTemporal != null) {
                        matches.putIfAbsent(normalize(bestTemporal.term()), List.of(bestTemporal));
                    }
                }
            }

            Set<String> measureTables = new LinkedHashSet<>();
            for (var definition : approved) {
                if ("MEASURE".equalsIgnoreCase(definition.kind())) {
                    String normalizedTerm = normalize(definition.term());
                    if (!normalizedTerm.isBlank()
                            && matchesTerm(normalizedQuestion, paddedQuestion, questionTokens, normalizedTerm)
                            && definition.table() != null) {
                        measureTables.add(definition.table().toLowerCase(Locale.ROOT));
                    }
                }
            }

            List<String> matchedTerms = new ArrayList<>(matches.keySet());
            matchedTerms.sort(Comparator.comparingInt(String::length).reversed());

            for (String term : matchedTerms) {
                List<SemanticDefinitionRepository.Definition> candidates = matches.get(term);
                SemanticDefinitionRepository.Definition definition;

                if (candidates.size() == 1 || sameSourceTable(candidates)) {
                    definition = pickPreferredCandidate(candidates, questionTokens);
                } else {
                    Set<String> contextSeeds = new LinkedHashSet<>(measureTables);
                    contextSeeds.addAll(discoveryTables);
                    if (contextSeeds.isEmpty()) {
                        contextSeeds.addAll(inferContextTables(snapshot, discoveryTables, questionTokens, approved));
                    }
                    definition = disambiguateByGraph(graph, snapshot, contextSeeds, candidates);
                    if (definition == null && autoBindAmbiguousByDiscovery && !discoveryTables.isEmpty()) {
                        definition = candidates.stream()
                                .filter(c -> c.table() != null && discoveryTables.contains(c.table().toLowerCase(Locale.ROOT)))
                                .findFirst()
                                .orElse(null);
                    }
                    if (definition == null) {
                        unresolved.add("Ambiguous semantic definition: " + term);
                        continue;
                    }
                }

                String kind = definition.kind() == null ? "" : definition.kind().toUpperCase(Locale.ROOT);
                if ("RATIO".equals(kind)) {
                    if (definition.numerator() == null || definition.denominator() == null) {
                        unresolved.add(definition.term() + " (missing ratio dependencies)");
                        continue;
                    }
                    calculations.add(new ResolvedAnalyticalRequest.Calculation(
                            definition.term(), "DIVIDE", definition.numerator(), definition.denominator(), "NULL"
                    ));
                    continue;
                }
                if (!kind.equals("DIMENSION") && !kind.equals("MEASURE")) {
                    unresolved.add(definition.term() + " (unsupported kind)");
                    continue;
                }

                Optional<ResolvedAnalyticalRequest.Binding> bindingOpt = toPhysicalBinding(snapshot, definition);
                if (bindingOpt.isEmpty()) {
                    unresolved.add(definition.term() + " (missing physical source)");
                    continue;
                }
                if ("DIMENSION".equals(kind)) {
                    addUniqueBinding(dimensions, bindingOpt.get());
                } else {
                    addUniqueBinding(measures, bindingOpt.get());
                }
            }

            if (!measures.isEmpty() && dimensions.isEmpty()) {
                Set<String> measureTablesForFallback = new LinkedHashSet<>();
                for (var m : measures) {
                    if (m.table() != null) measureTablesForFallback.add(m.table().toLowerCase(Locale.ROOT));
                }
                Set<String> reachable = reachableTables(snapshot, measureTablesForFallback);
                for (String token : questionTokens) {
                    if (token.length() < 3 || TEMPORAL_TRIGGERS.contains(token)) continue;
                    findUniqueDimensionColumnBinding(snapshot, reachable, measures, token)
                            .ifPresent(match -> addUniqueBinding(dimensions, match));
                }
            }

            for (var calculation : calculations) {
                for (String dependency : List.of(calculation.numeratorTerm(), calculation.denominatorTerm())) {
                    if (dependency == null || dependency.isBlank()) continue;
                    boolean alreadyBound = measures.stream()
                            .anyMatch(m -> normalize(m.businessTerm()).equals(normalize(dependency)));
                    if (alreadyBound) continue;
                    List<SemanticDefinitionRepository.Definition> candidates = approved.stream()
                            .filter(d -> "MEASURE".equalsIgnoreCase(d.kind()))
                            .filter(d -> normalize(d.term()).equals(normalize(dependency)))
                            .toList();
                    if (candidates.size() != 1) {
                        unresolved.add("Missing or ambiguous approved measure dependency: " + dependency);
                        continue;
                    }
                    toPhysicalBinding(snapshot, candidates.get(0))
                            .ifPresentOrElse(
                                    b -> addUniqueBinding(measures, b),
                                    () -> unresolved.add("Missing source for dependency: " + dependency)
                            );
                }
            }

            Set<String> measureTerms = new HashSet<>();
            for (var measure : measures) measureTerms.add(normalize(measure.businessTerm()));
            for (var calculation : calculations) {
                if (!measureTerms.contains(normalize(calculation.numeratorTerm()))
                        || !measureTerms.contains(normalize(calculation.denominatorTerm()))) {
                    unresolved.add(calculation.businessTerm() + " (unresolved ratio dependencies)");
                }
            }
        } else {
            deriveAndAutoApproveFromSnapshot(connectionId, snapshot, graph, questionTokens, dimensions, measures);
            catalogMeasures = List.copyOf(measures);
        }

        if (dimensions.isEmpty() && measures.isEmpty() && calculations.isEmpty()) {
            unresolved.add("No approved semantic concepts matched this question");
        }

        if (requirementExtractor != null) {
            try {
                List<String> catalogTerms = approved == null ? List.of() : approved.stream()
                        .map(SemanticDefinitionRepository.Definition::term)
                        .filter(Objects::nonNull)
                        .distinct()
                        .toList();
                var requirements = requirementExtractor.extract(question, catalogTerms);

                Set<String> expressionTerms = new LinkedHashSet<>();
                for (String calc : requirements.calculations()) {
                    String clean = AnalyticalRequirementExtractionService.sanitizeConceptTerm(calc);
                    if (!clean.isBlank()) expressionTerms.add(clean);
                }
                for (String reqMeasure : requirements.measures()) {
                    String clean = AnalyticalRequirementExtractionService.sanitizeConceptTerm(reqMeasure);
                    if (!clean.isBlank() && !hasEquivalentBinding(dimensions, measures, clean)) {
                        expressionTerms.add(clean);
                    }
                }

                Set<String> approvedExpressionKeys = new LinkedHashSet<>();
                if (expressionResolver != null && !expressionTerms.isEmpty()) {
                    var exprResolution = expressionResolver.resolve(
                            connectionId, snapshot.fingerprint(), expressionTerms, measures, catalogMeasures
                    );
                    for (String term : exprResolution.resolved().keySet()) {
                        approvedExpressionKeys.add(normalize(term));
                    }
                }

                Set<String> missingExpressions = new LinkedHashSet<>();
                for (String term : expressionTerms) {
                    if (!approvedExpressionKeys.contains(normalize(term)) && !hasCalculation(calculations, term)) {
                        missingExpressions.add(term);
                    }
                }

                if (expressionEvents != null && !missingExpressions.isEmpty()) {
                    try {
                        expressionEvents.publishEvent(new GenericExpressionBootstrapRunner.MissingExpressions(
                                connectionId, snapshot.fingerprint(), List.copyOf(missingExpressions)
                        ));
                    } catch (RuntimeException bootstrapFailure) {
                        log.warn("Expression bootstrap event failed: {}", bootstrapFailure.getMessage());
                    }
                }

                for (String requiredDim : requirements.dimensions()) {
                    String clean = AnalyticalRequirementExtractionService.sanitizeConceptTerm(requiredDim);
                    if (clean.isBlank()) continue;
                    boolean matched = hasExactTerm(dimensions, clean)
                            || (fallbackMode && hasFallbackDimensionMatch(dimensions, clean))
                            || satisfiesTemporalRequirement(dimensions, clean);
                    if (!matched && autoApproveSemanticDefinitions) {
                        matched = tryAutoBindAndApproveMeasureOrDim(
                                connectionId, snapshot, graph, discoveryTables, questionTokens, clean, "DIMENSION", dimensions
                        );
                    }
                    if (!matched) unresolved.add("Unresolved dimension: " + clean);
                }

                for (String requiredMeasure : requirements.measures()) {
                    String clean = AnalyticalRequirementExtractionService.sanitizeConceptTerm(requiredMeasure);
                    if (clean.isBlank()) continue;
                    boolean satisfied = hasExactTerm(measures, clean)
                            || hasCalculation(calculations, clean)
                            || approvedExpressionKeys.contains(normalize(clean))
                            || hasGraphAlignedMeasureMatch(graph, dimensions, measures, catalogMeasures, clean);
                    if (!satisfied && autoApproveSemanticDefinitions) {
                        satisfied = tryAutoBindAndApproveMeasureOrDim(
                                connectionId, snapshot, graph, discoveryTables, questionTokens, clean, "MEASURE", measures
                        );
                    }
                    if (!satisfied) unresolved.add("Unresolved measure: " + clean);
                }

                for (String requiredCalc : requirements.calculations()) {
                    String clean = AnalyticalRequirementExtractionService.sanitizeConceptTerm(requiredCalc);
                    if (clean.isBlank()) continue;
                    boolean satisfied = hasCalculation(calculations, clean)
                            || approvedExpressionKeys.contains(normalize(clean))
                            || fallbackMode;
                    if (!satisfied) {
                        unresolved.add("Unresolved calculation (approved expression required): " + clean);
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Requirement extraction unavailable: {}", ex.getMessage());
                unresolved.add("Unable to verify complete analytical requirements");
            }
        } else {
            unresolved.add("Analytical requirement extractor not configured");
        }

        for (var calculation : calculations) calculation.asExpression();

        boolean clarification = !unresolved.isEmpty();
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
                        ? "Please clarify or approve these analytical concepts: " + String.join("; ", unresolved)
                        : null
        );
    }

    private SemanticDefinitionRepository.Definition pickPreferredCandidate(
            List<SemanticDefinitionRepository.Definition> candidates,
            Set<String> questionTokens
    ) {
        if (candidates.size() == 1) return candidates.get(0);
        return candidates.stream()
                .max(Comparator.comparingInt(c -> {
                    int score = 0;
                    String col = c.column() == null ? "" : c.column().toLowerCase(Locale.ROOT);
                    String term = c.term() == null ? "" : c.term().toLowerCase(Locale.ROOT);
                    if (questionTokens.contains("brand") && (col.contains("brand") || term.contains("brand"))) score += 8;
                    if (questionTokens.contains("product") && (col.contains("product") || term.contains("product"))) score += 2;
                    if (c.aggregation() != null && !c.aggregation().isBlank()) score += 1;
                    return score;
                }))
                .orElse(candidates.get(0));
    }

    private boolean tryAutoBindAndApproveMeasureOrDim(
            String connectionId,
            SchemaSnapshot snapshot,
            SchemaGraphService.SchemaGraph graph,
            Set<String> discoveryTables,
            Set<String> questionTokens,
            String requiredTerm,
            String kind,
            List<ResolvedAnalyticalRequest.Binding> target
    ) {
        if (snapshot == null || snapshot.tables() == null) return false;
        Set<String> reqTokens = contentTokens(requiredTerm);
        if (reqTokens.isEmpty()) return false;

        Set<String> reachableFromDiscovery = (graph != null && !discoveryTables.isEmpty())
                ? graph.reachableTables(discoveryTables, 1)
                : reachableTables(snapshot, discoveryTables);

        ResolvedAnalyticalRequest.Binding best = null;
        int bestScore = 0;
        boolean tie = false;

        for (var table : snapshot.tables()) {
            if (isInternalTable(table) || table.columns() == null) continue;
            String tLower = table.name() == null ? "" : table.name().toLowerCase(Locale.ROOT);
            int tableBonus = 0;
            if (discoveryTables.contains(tLower)) {
                tableBonus = 10;
            } else if (reachableFromDiscovery.contains(tLower)) {
                tableBonus = 6;
            }
            SchemaGraphService.TableProfile profile = graph == null ? null : graph.profiles().get(tLower);
            if (profile != null && "DIMENSION".equals(kind)
                    && profile.role() == SchemaGraphService.TableRole.DIMENSION_CANDIDATE) {
                tableBonus += 2;
            }

            for (var col : table.columns()) {
                if (col.name() == null || col.name().isBlank()) continue;
                String cLower = col.name().toLowerCase(Locale.ROOT);
                boolean isNumeric = col.jdbcType() != null
                        && col.jdbcType().toLowerCase(Locale.ROOT).matches(".*(int|bigint|smallint|numeric|decimal|double|float|real|money).*");
                if ("MEASURE".equals(kind) && !isNumeric) continue;

                Set<String> colTokens = contentTokens(col.name());
                int overlap = countOverlap(reqTokens, colTokens);
                if (overlap == 0 && "MEASURE".equals(kind) && reqTokens.stream().anyMatch(VALUE_AMOUNT_TOKENS::contains)) {
                    if (VALUE_AMOUNT_TOKENS.stream().anyMatch(cLower::contains)) overlap = 1;
                }
                if (overlap == 0) continue;

                int score = overlap * 3 + tableBonus;
                if (score > bestScore) {
                    bestScore = score;
                    String agg = "MEASURE".equals(kind) ? decideAggregation(cLower, profile, questionTokens) : null;
                    best = new ResolvedAnalyticalRequest.Binding(
                            requiredTerm, table.schema(), table.name(), col.name(), col.jdbcType(), kind, agg
                    );
                    tie = false;
                } else if (score == bestScore && best != null
                        && !(Objects.equals(best.table(), table.name()) && Objects.equals(best.column(), col.name()))) {
                    tie = true;
                }
            }
        }

        if (best == null || (tie && !autoBindAmbiguousByDiscovery)) return false;
        addUniqueBinding(target, best);
        try {
            definitions.upsertApproved(
                    connectionId, snapshot.fingerprint(), requiredTerm, kind,
                    best.schema(), best.table(), best.column(), best.aggregation()
            );
        } catch (RuntimeException ex) {
            log.debug("Auto-approve insert skipped for term='{}': {}", requiredTerm, ex.getMessage());
        }
        return true;
    }

    private Set<String> discoverTableNames(String question) {
        if (sourceDiscoveryService == null) return Set.of();
        try {
            List<DiscoveryResult> results = sourceDiscoveryService.discoverDatabaseSources(question);
            Set<String> tables = new LinkedHashSet<>();
            for (DiscoveryResult r : results) {
                if (r.getName() != null && !r.getName().isBlank()) {
                    tables.add(r.getName().toLowerCase(Locale.ROOT));
                }
            }
            return tables;
        } catch (RuntimeException ex) {
            log.debug("Source discovery lookup skipped: {}", ex.getMessage());
            return Set.of();
        }
    }

    private void deriveAndAutoApproveFromSnapshot(
            String connectionId,
            SchemaSnapshot snapshot,
            SchemaGraphService.SchemaGraph graph,
            Set<String> questionTokens,
            List<ResolvedAnalyticalRequest.Binding> dimensions,
            List<ResolvedAnalyticalRequest.Binding> measures
    ) {
        if (snapshot == null || snapshot.tables() == null) return;

        Set<String> fkSourceColumns = new HashSet<>();
        if (snapshot.foreignKeys() != null) {
            for (var fk : snapshot.foreignKeys()) {
                if (fk.sourceTable() != null && fk.sourceColumn() != null) {
                    fkSourceColumns.add(fk.sourceTable().toLowerCase(Locale.ROOT) + "." + fk.sourceColumn().toLowerCase(Locale.ROOT));
                }
            }
        }

        int createdCount = 0;
        for (SchemaSnapshot.TableInfo table : snapshot.tables()) {
            if (isInternalTable(table) || table.columns() == null) continue;
            String tableLower = table.name() == null ? "" : table.name().toLowerCase(Locale.ROOT);
            SchemaGraphService.TableProfile profile = graph == null ? null : graph.profiles().get(tableLower);

            for (SchemaSnapshot.ColumnInfo col : table.columns()) {
                if (col.name() == null || col.name().isBlank()) continue;
                String term = col.name().replace('_', ' ').trim();
                String lowerCol = col.name().toLowerCase(Locale.ROOT);
                String type = col.jdbcType() == null ? "" : col.jdbcType().toLowerCase(Locale.ROOT);

                boolean isIdentifier = lowerCol.equals("id")
                        || lowerCol.endsWith("_id")
                        || lowerCol.endsWith("_key")
                        || fkSourceColumns.contains(tableLower + "." + lowerCol);
                boolean isNumeric = type.matches(".*(int|bigint|smallint|numeric|decimal|double|float|real|money).*");
                boolean isTemporal = type.contains("date") || type.contains("time")
                        || lowerCol.contains("date") || lowerCol.contains("month")
                        || lowerCol.contains("year") || lowerCol.contains("time");

                boolean decideMeasure = !isIdentifier && isNumeric && !isTemporal;
                String kind = decideMeasure ? "MEASURE" : "DIMENSION";
                String aggregation = decideMeasure ? decideAggregation(lowerCol, profile, questionTokens) : null;

                var binding = new ResolvedAnalyticalRequest.Binding(
                        term, table.schema(), table.name(), col.name(), col.jdbcType(), kind, aggregation
                );
                if (decideMeasure) addUniqueBinding(measures, binding);
                else addUniqueBinding(dimensions, binding);
                createdCount++;

                if (autoApproveSemanticDefinitions) {
                    try {
                        definitions.upsertApproved(
                                connectionId, snapshot.fingerprint(), term, kind,
                                table.schema(), table.name(), col.name(), aggregation
                        );
                    } catch (RuntimeException ex) {
                        log.debug("Auto-approve skipped for term='{}': {}", term, ex.getMessage());
                    }
                }
            }
        }
        log.info("Auto-derived {} semantic definitions ({} measures, {} dimensions) for fingerprint={}",
                createdCount, measures.size(), dimensions.size(), snapshot.fingerprint());
    }

    private String decideAggregation(String lowerCol, @Nullable SchemaGraphService.TableProfile profile, Set<String> questionTokens) {
        if (questionTokens.contains("average") || questionTokens.contains("avg") || lowerCol.contains("rate") || lowerCol.contains("score")) {
            return "AVG";
        }
        if (profile != null && profile.role() == SchemaGraphService.TableRole.DIMENSION_CANDIDATE) {
            return "AVG";
        }
        return "SUM";
    }

    private Set<String> inferContextTables(
            SchemaSnapshot snapshot,
            Set<String> discoveryTables,
            Set<String> questionTokens,
            List<SemanticDefinitionRepository.Definition> approved
    ) {
        Set<String> contextTables = new LinkedHashSet<>(discoveryTables);
        if (snapshot != null && snapshot.tables() != null) {
            for (var t : snapshot.tables()) {
                if (isInternalTable(t) || t.name() == null) continue;
                Set<String> tableTokens = singularTokens(normalize(t.name()));
                if (!tableTokens.isEmpty() && questionTokens.containsAll(tableTokens)) {
                    contextTables.add(t.name().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (contextTables.isEmpty() && approved != null) {
            for (var def : approved) {
                if (!"MEASURE".equalsIgnoreCase(def.kind()) || def.table() == null) continue;
                String normTerm = normalize(def.term());
                if (!normTerm.isBlank() && questionTokens.stream().anyMatch(normTerm::contains)) {
                    contextTables.add(def.table().toLowerCase(Locale.ROOT));
                }
            }
        }
        return contextTables;
    }

    private SemanticDefinitionRepository.Definition pickBestTemporalCandidate(
            SchemaGraphService.SchemaGraph graph,
            SchemaSnapshot snapshot,
            Set<String> contextTables,
            Map<String, List<SemanticDefinitionRepository.Definition>> temporalCandidates
    ) {
        List<SemanticDefinitionRepository.Definition> all = new ArrayList<>();
        for (var list : temporalCandidates.values()) all.addAll(list);
        if (all.size() == 1) return all.get(0);
        if (contextTables.isEmpty()) return null;
        return disambiguateByGraph(graph, snapshot, contextTables, all);
    }

    private boolean satisfiesTemporalRequirement(List<ResolvedAnalyticalRequest.Binding> dimensions, String requiredDim) {
        Set<String> reqTokens = singularTokens(normalize(requiredDim));
        if (reqTokens.stream().noneMatch(TEMPORAL_DIMENSION_WORDS::contains)) return false;
        return dimensions.stream().anyMatch(b -> {
            String jdbc = b.jdbcType() == null ? "" : b.jdbcType().toLowerCase(Locale.ROOT);
            if (jdbc.contains("date") || jdbc.contains("time")) return true;
            Set<String> termTokens = singularTokens(normalize(b.businessTerm()));
            Set<String> colTokens = singularTokens(normalize(b.column()));
            return termTokens.stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains)
                    || colTokens.stream().anyMatch(TEMPORAL_DIMENSION_WORDS::contains);
        });
    }

    private boolean hasFallbackDimensionMatch(List<ResolvedAnalyticalRequest.Binding> dimensions, String required) {
        Set<String> reqTokens = contentTokens(required);
        if (reqTokens.isEmpty()) return false;
        return dimensions.stream().anyMatch(b -> {
            Set<String> termTokens = contentTokens(b.businessTerm());
            Set<String> tableTokens = contentTokens(b.table());
            return termTokens.containsAll(reqTokens) || tableTokens.containsAll(reqTokens);
        });
    }

    private boolean isInternalTable(SchemaSnapshot.TableInfo table) {
        if (table == null || table.name() == null || table.name().isBlank()) return true;
        String lower = table.name().toLowerCase(Locale.ROOT).trim();
        for (String prefix : INTERNAL_TABLE_PREFIXES) {
            if (lower.startsWith(prefix)) return true;
        }
        return false;
    }

    private boolean matchesColumnFallback(String normalizedQuestion, String paddedQuestion, Set<String> questionTokens, SemanticDefinitionRepository.Definition definition) {
        if (definition.column() == null || definition.column().isBlank()) return false;
        String normCol = normalize(definition.column());
        if (normCol.isBlank()) return false;
        if (paddedQuestion.contains(" " + normCol + " ") || normalizedQuestion.contains(normCol)) return true;
        Set<String> colTokens = contentTokens(normCol);
        return colTokens.size() >= 2 && questionTokens.containsAll(colTokens);
    }

    private boolean sameSourceTable(List<SemanticDefinitionRepository.Definition> candidates) {
        if (candidates.size() <= 1) return true;
        String firstTable = candidates.get(0).table();
        String firstSchema = candidates.get(0).schema();
        if (firstTable == null || firstTable.isBlank()) return false;
        for (var c : candidates) {
            if (!Objects.equals(firstSchema, c.schema()) || !firstTable.equalsIgnoreCase(Objects.toString(c.table(), ""))) {
                return false;
            }
        }
        return true;
    }

    private SemanticDefinitionRepository.Definition disambiguateByGraph(
            SchemaGraphService.SchemaGraph graph,
            SchemaSnapshot snapshot,
            Set<String> measureTables,
            List<SemanticDefinitionRepository.Definition> candidates
    ) {
        Set<String> reachable = (graph != null && !measureTables.isEmpty())
                ? graph.reachableTables(measureTables, 2)
                : reachableTables(snapshot, measureTables);

        Set<String> referencedTargets = new HashSet<>();
        Map<String, Integer> incomingFkCount = new HashMap<>();
        if (snapshot != null && snapshot.foreignKeys() != null) {
            for (var fk : snapshot.foreignKeys()) {
                if (fk.targetTable() != null && fk.targetColumn() != null) {
                    String key = fk.targetTable().toLowerCase(Locale.ROOT) + "." + fk.targetColumn().toLowerCase(Locale.ROOT);
                    referencedTargets.add(key);
                    incomingFkCount.merge(fk.targetTable().toLowerCase(Locale.ROOT), 1, Integer::sum);
                }
            }
        }

        List<SemanticDefinitionRepository.Definition> scored = new ArrayList<>();
        int bestScore = Integer.MIN_VALUE;
        for (var candidate : candidates) {
            String t = candidate.table() == null ? "" : candidate.table().toLowerCase(Locale.ROOT);
            String c = candidate.column() == null ? "" : candidate.column().toLowerCase(Locale.ROOT);
            int score = 0;
            if (measureTables.contains(t)) score += 10;
            else if (reachable.contains(t)) score += 5;
            if (!t.isBlank() && !c.isBlank() && referencedTargets.contains(t + "." + c)) score += 6;
            score += Math.min(incomingFkCount.getOrDefault(t, 0), 3);
            if (graph != null) {
                SchemaGraphService.TableProfile profile = graph.profiles().get(t);
                if (profile != null) {
                    if (profile.role() == SchemaGraphService.TableRole.DIMENSION_CANDIDATE) score += 4;
                    else if (profile.role() == SchemaGraphService.TableRole.FACT_CANDIDATE) score -= 2;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                scored.clear();
                scored.add(candidate);
            } else if (score == bestScore) {
                scored.add(candidate);
            }
        }
        return scored.size() == 1 ? scored.get(0) : null;
    }

    private boolean hasEquivalentBinding(List<ResolvedAnalyticalRequest.Binding> dimensions, List<ResolvedAnalyticalRequest.Binding> measures, String required) {
        return hasExactTerm(dimensions, required) || hasExactTerm(measures, required);
    }

    private boolean hasGraphAlignedMeasureMatch(
            SchemaGraphService.SchemaGraph graph,
            List<ResolvedAnalyticalRequest.Binding> dimensions,
            List<ResolvedAnalyticalRequest.Binding> activeMeasures,
            List<ResolvedAnalyticalRequest.Binding> catalogMeasures,
            String requiredMeasure
    ) {
        Set<String> reqTokens = contentTokens(requiredMeasure);
        if (reqTokens.isEmpty()) return false;
        Set<String> activeTables = new LinkedHashSet<>();
        for (var m : activeMeasures) if (m.table() != null) activeTables.add(m.table().toLowerCase(Locale.ROOT));
        for (var d : dimensions) if (d.table() != null) activeTables.add(d.table().toLowerCase(Locale.ROOT));
        Set<String> reachable = graph == null ? activeTables : graph.reachableTables(activeTables, 2);

        List<ResolvedAnalyticalRequest.Binding> pool =
                (catalogMeasures != null && !catalogMeasures.isEmpty()) ? catalogMeasures : activeMeasures;

        if (findBestMeasureMatch(pool, reqTokens, reachable, true) != null) return true;
        if (findBestMeasureMatch(pool, reqTokens, reachable, false) != null) return true;

        boolean reqWantsValue = reqTokens.stream().anyMatch(VALUE_AMOUNT_TOKENS::contains);
        if (reqWantsValue) {
            List<ResolvedAnalyticalRequest.Binding> valueCandidates = pool.stream()
                    .filter(m -> {
                        Set<String> t = contentTokens(m.businessTerm());
                        Set<String> c = contentTokens(m.column());
                        return t.stream().anyMatch(VALUE_AMOUNT_TOKENS::contains)
                                || c.stream().anyMatch(VALUE_AMOUNT_TOKENS::contains);
                    })
                    .toList();
            return valueCandidates.size() == 1;
        }
        return false;
    }

    private ResolvedAnalyticalRequest.Binding findBestMeasureMatch(
            List<ResolvedAnalyticalRequest.Binding> pool,
            Set<String> reqTokens,
            Set<String> reachable,
            boolean enforceReachable
    ) {
        ResolvedAnalyticalRequest.Binding best = null;
        int bestScore = 0;
        boolean tie = false;

        for (var m : pool) {
            String tableLower = m.table() == null ? "" : m.table().toLowerCase(Locale.ROOT);
            if (enforceReachable && !reachable.isEmpty() && !reachable.contains(tableLower)) continue;
            Set<String> termTokens = contentTokens(m.businessTerm());
            Set<String> colTokens = contentTokens(m.column());
            int termOverlap = countOverlap(reqTokens, termTokens);
            int colOverlap = countOverlap(reqTokens, colTokens);
            int score = termOverlap * 2 + colOverlap;
            if (score <= 0 || (termOverlap == 0 && colOverlap == 0)) continue;
            if (score > bestScore) {
                bestScore = score;
                best = m;
                tie = false;
            } else if (score == bestScore && best != null
                    && !(Objects.equals(best.table(), m.table()) && Objects.equals(best.column(), m.column()))) {
                tie = true;
            }
        }
        return (best != null && !tie) ? best : null;
    }

    private int countOverlap(Set<String> a, Set<String> b) {
        int count = 0;
        for (String tok : a) if (b.contains(tok)) count++;
        return count;
    }

    private List<ResolvedAnalyticalRequest.Binding> buildValidCatalogMeasures(
            SchemaSnapshot snapshot,
            List<SemanticDefinitionRepository.Definition> approved
    ) {
        if (snapshot == null || snapshot.tables() == null || approved == null) return List.of();
        List<ResolvedAnalyticalRequest.Binding> result = new ArrayList<>();
        for (var def : approved) {
            if (!"MEASURE".equalsIgnoreCase(def.kind())) continue;
            toPhysicalBinding(snapshot, def).ifPresent(result::add);
        }
        return result;
    }

    private Optional<ResolvedAnalyticalRequest.Binding> toPhysicalBinding(
            SchemaSnapshot snapshot,
            SemanticDefinitionRepository.Definition definition
    ) {
        Optional<SchemaSnapshot.TableInfo> table = snapshot.tables().stream()
                .filter(t -> Objects.equals(t.schema(), definition.schema())
                        && Objects.equals(t.name(), definition.table()))
                .findFirst();
        if (table.isEmpty() || table.get().columns() == null) return Optional.empty();
        Optional<SchemaSnapshot.ColumnInfo> column = table.get().columns().stream()
                .filter(c -> Objects.equals(c.name(), definition.column()))
                .findFirst();
        if (column.isEmpty()) return Optional.empty();
        String kind = definition.kind() == null ? "" : definition.kind().toUpperCase(Locale.ROOT);
        return Optional.of(new ResolvedAnalyticalRequest.Binding(
                definition.term(), definition.schema(), definition.table(), definition.column(),
                column.get().jdbcType(), kind, definition.aggregation()
        ));
    }

    private boolean hasExactTerm(List<ResolvedAnalyticalRequest.Binding> bindings, String required) {
        Set<String> expected = singularTokens(normalize(required));
        if (expected.isEmpty()) return false;
        return bindings.stream().anyMatch(b -> {
            Set<String> actual = singularTokens(normalize(b.businessTerm()));
            return actual.equals(expected) || normalize(b.businessTerm()).equals(normalize(required));
        });
    }

    private boolean hasCalculation(List<ResolvedAnalyticalRequest.Calculation> calculations, String required) {
        Set<String> expected = singularTokens(normalize(required));
        if (expected.isEmpty()) return false;
        return calculations.stream().anyMatch(c -> {
            Set<String> actual = singularTokens(normalize(c.businessTerm()));
            return actual.equals(expected) || normalize(c.businessTerm()).equals(normalize(required));
        });
    }

    private void addUniqueBinding(List<ResolvedAnalyticalRequest.Binding> target, ResolvedAnalyticalRequest.Binding candidate) {
        boolean exists = target.stream().anyMatch(b ->
                Objects.equals(b.schema(), candidate.schema())
                        && Objects.equals(b.table(), candidate.table())
                        && Objects.equals(b.column(), candidate.column()));
        if (!exists) target.add(candidate);
    }

    private Optional<ResolvedAnalyticalRequest.Binding> findUniqueDimensionColumnBinding(
            SchemaSnapshot snapshot,
            Set<String> reachableTables,
            List<ResolvedAnalyticalRequest.Binding> measures,
            String singularToken
    ) {
        if (snapshot.tables() == null || snapshot.tables().isEmpty()) return Optional.empty();
        List<ResolvedAnalyticalRequest.Binding> matches = new ArrayList<>();
        for (var table : snapshot.tables()) {
            if (isInternalTable(table) || table.columns() == null) continue;
            String tableLower = table.name().toLowerCase(Locale.ROOT);
            if (!reachableTables.isEmpty() && !reachableTables.contains(tableLower)) continue;
            for (var col : table.columns()) {
                if (col.name() == null || col.name().isBlank()) continue;
                String lowerCol = col.name().toLowerCase(Locale.ROOT);
                if (lowerCol.equals("id") || lowerCol.endsWith("_id") || lowerCol.endsWith("_key")) continue;
                String type = col.jdbcType() == null ? "" : col.jdbcType().toLowerCase(Locale.ROOT);
                if (type.matches(".*(int|numeric|decimal|double|float|real|money).*")) continue;
                boolean isMeasure = measures.stream().anyMatch(m ->
                        Objects.equals(m.table(), table.name()) && Objects.equals(m.column(), col.name()));
                if (isMeasure) continue;
                Set<String> colTokens = singularTokens(normalize(col.name()));
                if (colTokens.contains(singularToken)) {
                    matches.add(new ResolvedAnalyticalRequest.Binding(
                            col.name().replace('_', ' ').trim(),
                            table.schema(), table.name(), col.name(), col.jdbcType(), "DIMENSION", null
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
                if (seedTables.contains(src) && !tgt.isBlank()) reachable.add(tgt);
                if (seedTables.contains(tgt) && !src.isBlank()) reachable.add(src);
            }
        }
        return reachable;
    }

    private boolean matchesTerm(String normalizedQuestion, String paddedQuestion, Set<String> questionTokens, String normalizedTerm) {
        if (paddedQuestion.contains(" " + normalizedTerm + " ") || normalizedQuestion.contains(normalizedTerm)) return true;
        Set<String> termTokens = contentTokens(normalizedTerm);
        if (!termTokens.isEmpty() && questionTokens.containsAll(termTokens)) return true;
        List<String> stems = termTokens.stream().filter(t -> !GENERIC_ENTITY_SUFFIXES.contains(t)).toList();
        return !stems.isEmpty() && questionTokens.containsAll(stems);
    }

    private Set<String> contentTokens(String normalized) {
        Set<String> out = new LinkedHashSet<>();
        for (String tok : singularTokens(normalized)) {
            if (!MATCH_STOP_WORDS.contains(tok)) out.add(tok);
        }
        return out;
    }

    private Set<String> canonicalTokens(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String raw : normalize(text).split("\\s+")) {
            if (!raw.isBlank()) tokens.add(singularize(raw));
        }
        return tokens;
    }

    private Set<String> singularTokens(String normalized) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : normalized.split("\\s+")) {
            if (!raw.isBlank()) out.add(singularize(raw));
        }
        return out;
    }

    private String singularize(String word) {
        if (word.endsWith("ies") && word.length() > 4) return word.substring(0, word.length() - 3) + "y";
        if (word.endsWith("s") && !word.endsWith("ss") && word.length() > 3) return word.substring(0, word.length() - 1);
        return word;
    }

    private String normalize(String value) {
        if (value == null) return "";
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }
}