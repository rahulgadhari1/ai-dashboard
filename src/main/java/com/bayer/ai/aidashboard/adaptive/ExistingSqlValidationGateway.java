package com.bayer.ai.aidashboard.adaptive;

import com.bayer.ai.aidashboard.model.ValidationResult;
import com.bayer.ai.aidashboard.service.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Primary
@RequiredArgsConstructor
@Slf4j
public class ExistingSqlValidationGateway implements SqlValidationGateway {

    private final SnapshotSqlValidationGateway snapshotGuard;
    private final SqlScopeValidator scope;
    private final SqlMetadataValidator metadata;
    private final SqlAggregationValidator aggregation;
    private final SqlAnalyticsSemanticValidator semantic;
    private final AnalyticalPlanningService planning;
    private final AnalyticalPlanResolutionService resolution;
    private final SqlExecutionValidator execution;

    @Override
    public void validate(String connectionId, SchemaSnapshot snapshot, String sql) {
        log.debug("Running SQL validation gateway for connection={}", connectionId);
        snapshotGuard.validate(connectionId, snapshot, sql);
        check(connectionId, scope.validate(connectionId, sql), "scope");
        check(connectionId, metadata.validate(connectionId, sql), "metadata");
        check(connectionId, aggregation.validate(connectionId, sql), "aggregation");
        check(connectionId, execution.validate(connectionId, sql), "execution");
    }

    public void validateWithQuestion(String connectionId, SchemaSnapshot snapshot, String question, String sql) {
        // Semantic validation precedes database execution to avoid unnecessary execution calls.
        log.debug("Running question-aware SQL validation gateway for connection={}, question='{}'", connectionId, question);
        snapshotGuard.validate(connectionId, snapshot, sql);
        check(connectionId, scope.validate(connectionId, sql), "scope");
        check(connectionId, metadata.validate(connectionId, sql), "metadata");
        check(connectionId, aggregation.validate(connectionId, sql), "aggregation");

        AnalyticalPlan plan = resolution.resolve(connectionId, planning.plan(connectionId, question));
        if (plan.needsClarification()) {
            throw new IllegalArgumentException(plan.clarificationQuestion());
        }

        check(connectionId, semantic.validate(connectionId, plan, sql), "semantic");
        check(connectionId, execution.validate(connectionId, sql), "execution");
    }

    private void check(String connectionId, ValidationResult result, String stage) {
        if (result == null) {
            throw new IllegalArgumentException("SQL validation returned null result at stage='" + stage + "'");
        }
        if (!result.isValid()) {
            List<String> errors = result.getErrors();
            String message = (errors == null || errors.isEmpty())
                    ? "Validation failed with no details"
                    : String.join("; ", errors);
            log.warn("SQL validation failed for connection={} at stage='{}': {}", connectionId, stage, message);
            throw new IllegalArgumentException("[" + stage + "] " + message);
        }
    }
}