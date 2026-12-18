package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class AdaptiveSqlOrchestrator {

    private static final int MAX_ATTEMPTS = 3;

    private final SchemaKnowledgeService knowledge;
    private final DatabaseConnectionRegistry connections;
    private final DialectRegistry dialects;
    private final SqlValidationGateway validation;
    private final SqlLearningRepository memory;
    private final GenericSemanticResolutionService semanticResolver;
    private final SemanticPlanPromptService semanticPrompts;
    private final SemanticConceptCoverageService conceptCoverage;
    private final StructuredAnalyticalIntentService structuredIntent;
    private final AnalyticalSqlAstValidator analyticalAst;
    private final SqlCandidateGenerator generator;

    public String generate(String connectionId, String question) {

        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question required");
        }

        SchemaSnapshot snapshot = knowledge.current(connectionId);

        ResolvedAnalyticalRequest resolved =
                structuredIntent.enrich(
                        semanticResolver.resolve(connectionId, question)
                );

        if (resolved.needsClarification()) {
            throw new IllegalArgumentException(
                    resolved.clarificationQuestion()
            );
        }

        conceptCoverage.check(resolved).requireComplete();

        String requirements = semanticPrompts.build(resolved);

        List examples = memory.verifiedExamplesForQuestion(
                connectionId,
                snapshot.fingerprint(),
                snapshot.dialect(),
                question,
                3
        );

        List rawFailureHints = memory.recentFailureHints(
                connectionId,
                snapshot.fingerprint(),
                snapshot.dialect(),
                3
        );

        Set<String> uniqueHints = new LinkedHashSet<>();
        if (rawFailureHints != null) {
            for (Object hintObj : rawFailureHints) {
                if (hintObj != null) {
                    String hint = String.valueOf(hintObj).trim();
                    if (!hint.isEmpty()) {
                        uniqueHints.add(hint);
                    }
                }
            }
        }

        String schemaLessons = uniqueHints.isEmpty()
                ? ""
                : "Schema lessons from prior runs (avoid repeating): " + String.join(" | ", uniqueHints);
        String diagnostic = schemaLessons;
        String lastFailure = "No candidate generated";

        Set seen = new HashSet();

        log.info(
                "Adaptive SQL generation started. connection={}, fingerprint={}, " +
                        "dimensions={}, measures={}, calculations={}, examples={}, failureHints={}",
                connectionId,
                snapshot.fingerprint(),
                resolved.dimensions().size(),
                resolved.measures().size(),
                resolved.calculations().size(),
                examples.size(),
                uniqueHints.size()
        );

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {

            if (!knowledge.current(connectionId)
                    .fingerprint()
                    .equals(snapshot.fingerprint())) {

                throw new IllegalStateException(
                        "Schema changed during SQL generation"
                );
            }

            log.info(
                    "Adaptive SQL generation attempt {}/{}",
                    attempt,
                    MAX_ATTEMPTS
            );

            String sql = generator.generateResolved(
                    question,
                    snapshot,
                    resolved,
                    requirements,
                    examples,
                    diagnostic
            );

            String normalizedSql = normalizeSqlCandidate(sql);
            String candidateHash = sha256(normalizedSql);

            log.info(
                    "SQL candidate received. attempt={}, length={}, sha256={}",
                    attempt,
                    normalizedSql.length(),
                    candidateHash
            );

            if (!seen.add(normalizedSql) && attempt > 1) {
                log.warn(
                        "Repeated SQL candidate detected. attempt={}, sha256={}, previousFailure={}",
                        attempt,
                        candidateHash,
                        lastFailure
                );
            }

            try {
                log.info("Running analytical AST validation. attempt={}", attempt);
                analyticalAst.validate(resolved, normalizedSql);
                log.info("Analytical AST validation passed. attempt={}", attempt);

                if (validation instanceof ExistingSqlValidationGateway existing) {
                    existing.validateWithQuestion(
                            connectionId,
                            snapshot,
                            question,
                            normalizedSql
                    );
                } else {
                    validation.validate(
                            connectionId,
                            snapshot,
                            normalizedSql
                    );

                    try (Connection connection =
                                 connections.get(connectionId).getConnection()) {
                        dialects.require(
                                connection.getMetaData().getDatabaseProductName()
                        ).plan(connection, normalizedSql);
                    }
                }

                log.info(
                        "SQL validation and database planning passed. attempt={}, sha256={}",
                        attempt,
                        candidateHash
                );

                recordSafely(
                        connectionId,
                        snapshot.fingerprint(),
                        snapshot.dialect(),
                        question,
                        normalizedSql,
                        "PLANNED",
                        null,
                        null
                );
                approveSafely(
                        connectionId,
                        snapshot.fingerprint(),
                        snapshot.dialect(),
                        question,
                        normalizedSql
                );

                return normalizedSql;

            } catch (SQLException ex) {
                String currentFailure = "Database planning failed [SQLSTATE="
                        + ex.getSQLState()
                        + "]: "
                        + ex.getMessage();
                lastFailure = currentFailure;
                diagnostic = mergeDiagnostic(schemaLessons, currentFailure);

                log.warn(
                        "SQL database planning failed. attempt={}, sha256={}, sqlState={}, reason={}",
                        attempt,
                        candidateHash,
                        ex.getSQLState(),
                        ex.getMessage()
                );

                recordSafely(
                        connectionId,
                        snapshot.fingerprint(),
                        snapshot.dialect(),
                        question,
                        normalizedSql,
                        "FAILED",
                        ex.getSQLState(),
                        currentFailure
                );

            } catch (RuntimeException ex) {
                String currentFailure = "SQL validation failed: " + ex.getMessage();
                lastFailure = currentFailure;
                diagnostic = mergeDiagnostic(schemaLessons, currentFailure);

                log.warn(
                        "SQL validation failed. attempt={}, sha256={}, type={}, reason={}",
                        attempt,
                        candidateHash,
                        ex.getClass().getSimpleName(),
                        ex.getMessage()
                );

                recordSafely(
                        connectionId,
                        snapshot.fingerprint(),
                        snapshot.dialect(),
                        question,
                        normalizedSql,
                        "FAILED",
                        null,
                        currentFailure
                );
            }
        }

        throw new IllegalStateException(
                "No valid SQL after " + MAX_ATTEMPTS
                        + " attempts. Last failure: " + lastFailure
        );
    }

    private String mergeDiagnostic(String schemaLessons, String currentFailure) {
        if (schemaLessons == null || schemaLessons.isBlank()) {
            return currentFailure;
        }
        if (currentFailure == null || currentFailure.isBlank() || schemaLessons.contains(currentFailure)) {
            return schemaLessons;
        }
        return schemaLessons + " | Latest error: " + currentFailure;
    }

    private void approveSafely(
            String connectionId,
            String fingerprint,
            String dialect,
            String question,
            String sql
    ) {
        try {
            memory.markApproved(connectionId, fingerprint, dialect, question, sql);
        } catch (RuntimeException ex) {
            log.warn("Failed to mark SQL as APPROVED in learning repository: {}", ex.getMessage());
        }
    }

    private void recordSafely(
            String connectionId,
            String fingerprint,
            String dialect,
            String question,
            String sql,
            String status,
            String sqlState,
            String diagnostic
    ) {
        try {
            memory.record(
                    connectionId,
                    fingerprint,
                    dialect,
                    question,
                    sql,
                    status,
                    sqlState,
                    diagnostic
            );
        } catch (RuntimeException ex) {
            log.warn("Failed to record SQL attempt in learning repository: {}", ex.getMessage());
        }
    }

    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String normalizeSqlCandidate(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL candidate cannot be empty");
        }

        String normalized = sql.strip()
                .replaceFirst("(?is)^```(?:sql)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .strip();

        if (normalized.endsWith(";")) {
            normalized = normalized.substring(0, normalized.length() - 1).stripTrailing();
        }

        if (normalized.contains(";")) {
            throw new IllegalArgumentException(
                    "Multiple SQL statements or internal statement separators are not allowed"
            );
        }

        return normalized;
    }
}