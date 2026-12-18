package com.bayer.ai.aidashboard.adaptive;

import java.util.List;

public interface SqlCandidateGenerator {
    String generate(String question, SchemaSnapshot schema,
                    List<SemanticCatalogService.Mapping> mappings,
                    List<String> approvedExamples, String previousDiagnostic);

    default String generateResolved(String question, SchemaSnapshot schema,
            ResolvedAnalyticalRequest resolved, String semanticPrompt,
            List<String> approvedExamples, String previousDiagnostic) {
        throw new UnsupportedOperationException("Generator does not support schema-bound semantics");
    }
}
