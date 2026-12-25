package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

@Component
public class RepairConstraintAssembler {

    public String buildRepairDirective(
            int attempt,
            int maxAttempts,
            String previousSqlHash,
            boolean repeatedCandidate,
            SchemaColumnAllowlistProvider.SchemaSnapshot snapshot,
            SchemaColumnAllowlistProvider.RepairConstraints constraints,
            List<String> recentErrors
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("REPAIR_DIRECTIVE (attempt ").append(attempt).append('/').append(maxAttempts).append("):\n");

        if (repeatedCandidate) {
            sb.append("- CRITICAL: Previous SQL (sha256=").append(previousSqlHash)
                    .append(") was rejected and repeated identically. You MUST change the query plan.\n");
            sb.append("- Do NOT attach unverified join keys to fact tables. Route cross-subject aggregations through verified FK/bridge relations or CTEs keyed only by proven shared keys.\n");
        }

        if (constraints != null && !constraints.forbiddenColumns().isEmpty()) {
            sb.append("- FORBIDDEN_COLUMNS (never reference): ")
                    .append(String.join(", ", constraints.forbiddenColumns())).append('\n');
        }

        if (constraints != null && !constraints.forbiddenJoinPredicates().isEmpty()) {
            sb.append("- FORBIDDEN_JOIN_PREDICATES (never emit): ")
                    .append(String.join(" | ", constraints.forbiddenJoinPredicates())).append('\n');
        }

        sb.append("- SQL_SAFETY_RULES:\n")
                .append("  1. Every column/alias referenced in an outer SELECT, GROUP BY, HAVING, or JOIN MUST be projected in that CTE or base table.\n")
                .append("  2. Never subtract two dates and compare to an INTERVAL directly; use date-plus-interval bounds or numeric day differences.\n")
                .append("  3. Guard division denominators with NULLIF(..., 0) and avoid nested aggregate calls.\n");

        String allowlist = snapshot == null ? "" : new SchemaColumnAllowlistProvider(null).formatAllowlistBlock(snapshot);
        if (!allowlist.isBlank()) {
            sb.append('\n').append(allowlist);
        }

        if (recentErrors != null && !recentErrors.isEmpty()) {
            sb.append("\nLAST_VALIDATOR_ERRORS:\n");
            for (String err : recentErrors) {
                if (err != null && !err.isBlank()) {
                    sb.append("- ").append(err.trim()).append('\n');
                }
            }
        }

        return sb.toString().trim();
    }

    public boolean shouldAbortOnDuplicate(
            int attempt,
            int maxAttempts,
            boolean repeatedCandidate,
            Set<String> activeForbiddenPredicates
    ) {
        if (!repeatedCandidate) {
            return false;
        }
        if (attempt >= maxAttempts) {
            return true;
        }
        // Allow one escalated repair pass if we still have attempts and non-empty constraints;
        // if already escalated past attempt 2 with identical hash, stop burning tokens.
        return attempt >= 2 && activeForbiddenPredicates != null && !activeForbiddenPredicates.isEmpty();
    }
}