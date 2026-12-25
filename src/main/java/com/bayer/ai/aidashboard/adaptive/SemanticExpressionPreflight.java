package com.bayer.ai.aidashboard.adaptive;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Deterministic preflight before expensive SQL generation. */
public final class SemanticExpressionPreflight {
    private SemanticExpressionPreflight() {}
    public static void requireValid(ResolvedAnalyticalRequest request) {
        if (request.needsClarification() || !request.unresolvedConcepts().isEmpty())
            throw new IllegalArgumentException("Unresolved analytical concepts: " + request.unresolvedConcepts());
        Set<String> approved = new HashSet<>();
        for (var binding : request.measures()) {
            if (binding.businessTerm() == null || binding.businessTerm().isBlank())
                throw new IllegalArgumentException("Measure has no semantic term");
            if (binding.table() == null || binding.table().isBlank()
                    || binding.column() == null || binding.column().isBlank())
                throw new IllegalArgumentException("Measure has no physical binding: " + binding.businessTerm());
            approved.add(binding.businessTerm().strip().toLowerCase(Locale.ROOT));
        }
        Set<String> calculationTerms = new HashSet<>();
        for (var calculation : request.calculations()) {
            if (calculation.businessTerm() == null || calculation.businessTerm().isBlank()
                    || !calculationTerms.add(calculation.businessTerm().strip().toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException("Duplicate or blank calculation term");
            calculation.asExpression().requireApprovedBindings(approved);
        }
    }
}
