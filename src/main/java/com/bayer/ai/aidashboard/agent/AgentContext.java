package com.bayer.ai.aidashboard.agent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public record AgentContext(
        String sessionId,
        String connectionId,
        String question,
        int maxSteps,
        List<AgentStepResult> history,
        Set<String> seenSqlHashes,
        String lastCandidateSql,
        String lastValidationError,
        String finalSql
) {
    public AgentContext {
        Objects.requireNonNull(connectionId, "connectionId");
        Objects.requireNonNull(question, "question");
        history = history == null ? List.of() : List.copyOf(history);
        seenSqlHashes = seenSqlHashes == null ? Set.of() : Set.copyOf(seenSqlHashes);
        maxSteps = Math.max(1, maxSteps);
    }

    public static AgentContext start(String sessionId, String connectionId, String question, int maxSteps) {
        return new AgentContext(
                sessionId, connectionId, question, maxSteps,
                List.of(), Set.of(), null, null, null
        );
    }

    public AgentContext appendStep(AgentStepResult step) {
        List<AgentStepResult> nextHistory = new ArrayList<>(history);
        nextHistory.add(step);

        Set<String> nextHashes = new HashSet<>(seenSqlHashes);
        String nextSql = lastCandidateSql;
        String nextError = lastValidationError;
        String nextFinal = finalSql;

        if (step.candidateSql() != null && !step.candidateSql().isBlank()) {
            nextSql = step.candidateSql();
            if (step.sqlHash() != null) {
                nextHashes.add(step.sqlHash());
            }
        }
        if ("ERROR".equals(step.status()) || "INVALID".equals(step.status())) {
            nextError = step.observation();
        } else if ("VALID".equals(step.status())) {
            nextError = null;
        }
        if ("FINAL".equals(step.status()) && step.candidateSql() != null) {
            nextFinal = step.candidateSql();
        }

        return new AgentContext(
                sessionId, connectionId, question, maxSteps,
                nextHistory, nextHashes, nextSql, nextError, nextFinal
        );
    }
}