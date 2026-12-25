package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Minimal, dialect-neutral safety & contract gate for generated SQL candidates.
 */
@Component
public class SqlPipelineGuard {

    private static final Pattern FORBIDDEN_DML_DDL = Pattern.compile(
            "(?i)\\b(insert|update|delete|drop|alter|truncate|create|grant|revoke|copy|call|merge)\\b"
    );

    public List<SqlPipelineIssue> check(
            SchemaSnapshot snapshot,
            ResolvedAnalyticalRequest plan,
            AnalyticalTemporalContract temporalContract,
            String sql
    ) {
        List<SqlPipelineIssue> issues = new ArrayList<>();
        if (sql == null || sql.isBlank()) {
            issues.add(SqlPipelineIssue.retryable(
                    SqlPipelineErrorCode.EMPTY_SQL, "candidate", "Generated SQL is empty"));
            return issues;
        }

        String trimmed = sql.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);

        if (snapshot != null && plan != null
                && snapshot.fingerprint() != null
                && !snapshot.fingerprint().equals(plan.schemaFingerprint())) {
            issues.add(SqlPipelineIssue.fatal(
                    SqlPipelineErrorCode.SCHEMA_FINGERPRINT_MISMATCH,
                    "binding",
                    "Schema fingerprint mismatch between snapshot and plan"
            ));
        }

        // Reject stacked statements (trailing semicolon is tolerated only at the very end)
        String withoutTrailingSemi = trimmed.endsWith(";")
                ? trimmed.substring(0, trimmed.length() - 1)
                : trimmed;
        if (withoutTrailingSemi.contains(";")) {
            issues.add(SqlPipelineIssue.fatal(
                    SqlPipelineErrorCode.STACKED_STATEMENTS,
                    "safety",
                    "Stacked SQL statements are not allowed"
            ));
        }

        if (!(lower.startsWith("select ") || lower.startsWith("with "))
                || FORBIDDEN_DML_DDL.matcher(lower).find()) {
            issues.add(SqlPipelineIssue.fatal(
                    SqlPipelineErrorCode.NON_READ_ONLY,
                    "safety",
                    "Only read-only SELECT or WITH CTE queries are allowed"
            ));
        }

        if (temporalContract != null
                && !temporalContract.requiresTimeBucketing()
                && lower.contains("date_trunc(")) {
            issues.add(SqlPipelineIssue.retryable(
                    SqlPipelineErrorCode.UNREQUESTED_TIME_BUCKETING,
                    "ast",
                    "DATE_TRUNC present without requested time buckets"
            ));
        }

        return issues;
    }
}