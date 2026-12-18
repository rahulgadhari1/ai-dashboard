package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import java.util.Optional;

/**
 * Drop-in facade: call generateSql(question) from SqlAgentService instead of
 * calling LlmService directly. Existing LlmService is not modified.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SchemaDrivenSqlBuilderIntegration {
    private final SchemaDrivenSqlBuilderService builder;
    private final LlmService llmService;
    private final SqlSafetyService safety;
    private final SqlScopeValidator scope;
    private final SqlMetadataValidator metadata;
    private final SqlAnalyticsSemanticValidator semantics;
    private final SqlAggregationValidator aggregation;
    private final AnalyticalPlanningService planning;

    public String generateSql(String question) {
        Optional<String> deterministic = builder.tryBuild(question);
        if (deterministic.isPresent()) {
            String candidate = deterministic.get();
            try {
                candidate = safety.validateAndFix(candidate);
                ValidationResult a = scope.validate(candidate);
                ValidationResult b = metadata.validate(candidate);
                ValidationResult c = semantics.validate(planning.plan(question), candidate);
                ValidationResult d = aggregation.validate(candidate);
                if (a.isValid() && b.isValid() && c.isValid() && d.isValid()) {
                    log.info("Using validated metadata-driven SQL");
                    return candidate;
                }
                log.info("Deterministic SQL did not pass validation; using existing LLM pipeline");
            } catch (RuntimeException ex) {
                log.info("Deterministic SQL rejected; using existing LLM pipeline: {}", ex.getMessage());
            }
        }
        return llmService.generateSql(question);
    }
}
