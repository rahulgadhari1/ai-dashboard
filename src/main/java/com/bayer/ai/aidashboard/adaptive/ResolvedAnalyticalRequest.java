package com.bayer.ai.aidashboard.adaptive;

import java.util.List;
import java.util.Objects;

public record ResolvedAnalyticalRequest(
        String connectionId, String schemaFingerprint, String originalQuestion,
        List<Binding> dimensions, List<Binding> measures, List<Calculation> calculations,
        List<String> unresolvedConcepts, boolean needsClarification, String clarificationQuestion,
        List<FilterRequirement> filters, List<TimeRequirement> timeRequirements,
        List<RankingRequirement> rankings, List<String> aggregationGrain,
        List<SortRequirement> sorting) {

    public ResolvedAnalyticalRequest {
        Objects.requireNonNull(connectionId, "connectionId");
        Objects.requireNonNull(schemaFingerprint, "schemaFingerprint");
        originalQuestion = Objects.requireNonNullElse(originalQuestion, "");
        dimensions = List.copyOf(dimensions);
        measures = List.copyOf(measures);
        calculations = List.copyOf(calculations);
        unresolvedConcepts = List.copyOf(unresolvedConcepts);
        filters = List.copyOf(filters);
        timeRequirements = List.copyOf(timeRequirements);
        rankings = List.copyOf(rankings);
        aggregationGrain = List.copyOf(aggregationGrain);
        sorting = List.copyOf(sorting);
    }

    /** Backwards-compatible constructor used by the earlier semantic resolver. */
    public ResolvedAnalyticalRequest(String connectionId, String schemaFingerprint,
                                     String originalQuestion, List<Binding> dimensions, List<Binding> measures,
                                     List<Calculation> calculations, List<String> unresolvedConcepts,
                                     boolean needsClarification, String clarificationQuestion) {
        this(connectionId, schemaFingerprint, originalQuestion, dimensions, measures,
                calculations, unresolvedConcepts, needsClarification, clarificationQuestion,
                List.of(), List.of(), List.of(), List.of(), List.of());
    }

    public record Binding(String businessTerm, String schema, String table, String column,
                          String jdbcType, String role, String aggregation) {}
    public record Calculation(String businessTerm, String operator, String numeratorTerm,
                              String denominatorTerm, String zeroDivisionPolicy) {
        public AnalyticalExpression asExpression() {
            if (!"DIVIDE".equalsIgnoreCase(operator))
                throw new IllegalArgumentException("Unregistered calculation operator: " + operator);
            if (numeratorTerm == null || numeratorTerm.isBlank() || denominatorTerm == null || denominatorTerm.isBlank())
                throw new IllegalArgumentException("Missing approved calculation operands: " + businessTerm);
            return new AnalyticalExpression(businessTerm, AnalyticalExpression.Operator.DIVIDE,
                    List.of(reference(numeratorTerm), reference(denominatorTerm)), null, null, null);
        }
        private static AnalyticalExpression reference(String term) {
            return new AnalyticalExpression(term, AnalyticalExpression.Operator.REFERENCE,
                    List.of(), term, null, null);
        }
    }
    public record FilterRequirement(String dimensionTerm, String operator, String literal) {}
    public record TimeRequirement(String dimensionTerm, String granularity,
                                  String startInclusive, String endExclusive) {}
    public record RankingRequirement(String measureTerm, String direction,
                                     List<String> partitionTerms, Integer topN) {
        public RankingRequirement { partitionTerms = List.copyOf(partitionTerms); }
    }
    public record SortRequirement(String conceptTerm, String direction) {}
}
