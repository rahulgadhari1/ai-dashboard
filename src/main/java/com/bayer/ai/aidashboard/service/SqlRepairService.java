package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.Exception.AnalyticalClarificationException;
import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class SqlRepairService {
    private final ChatClient chatClient;
    private final SchemaMetadataService schemaMetadataService;
    private final SqlMetadataValidator sqlMetadataValidator;
    private final SqlScopeValidator sqlScopeValidator;
    private final SqlSafetyService sqlSafetyService;
    private final AnalyticalPlanningService planningService;
    private final JoinGraphService joinGraphService;
    private final SchemaGroundingService schemaGroundingService;

    public static final class SqlRepairStalledException extends RuntimeException {
        public SqlRepairStalledException(String message) {
            super(message);
        }
    }

    public String repairSql(String sql) {
        List<String> errors = new ArrayList<>();
        ValidationResult a = sqlScopeValidator.validate(sql), b = sqlMetadataValidator.validate(sql);
        if (!a.isValid()) errors.addAll(a.getErrors());
        if (!b.isValid()) errors.addAll(b.getErrors());
        return errors.isEmpty() ? sql : repairSql(sql, errors);
    }

    public String repairSql(String sql, List<String> errors) {
        return repair(sql, errors, "Preserve the original SQL meaning and output grain.");
    }

    public String repairSql(String sql, List<String> errors, AnalyticalPlan plan) {
        Objects.requireNonNull(plan, "plan");
        if (plan.needsClarification()) throw new AnalyticalClarificationException(plan.clarificationQuestion());
        return repair(sql, errors, plan.requirementsText());
    }

    private String repair(String sql, List<String> errors, String requirements) {
        String rankingHint = errors.stream().anyMatch(e -> e.contains("RANK or DENSE_RANK"))
                ? "\nRANKING RULE: Wrap aggregation in a CTE with DENSE_RANK() or RANK() and filter outside.\n"
                : "";

        String response = chatClient.prompt()
                .system("Repair one read-only PostgreSQL SELECT. Use only verified tables, joins, and measures. Return SQL only.")
                .user("REQUIREMENTS:\n" + requirements
                        + rankingHint
                        + "\nERRORS:\n" + String.join("\n", errors)
                        + "\nINVALID SQL:\n" + sql
                        + "\nSCHEMA:\n" + schemaGroundingService.verifiedSchema()
                        + "\nJOINS:\n" + joinGraphService.buildJoinGuidancePrompt())
                .call()
                .content();

        if (response == null || response.isBlank()) {
            throw new SqlRepairStalledException("SQL repair returned empty response");
        }
        String candidate = sqlSafetyService.validateAndFix(
                response.replaceAll("(?i)```sql", "").replace("```", "").trim());
        if (canonical(candidate).equals(canonical(sql))) {
            throw new SqlRepairStalledException("SQL repair made no progress: " + errors);
        }
        return candidate;
    }

    private String canonical(String sql) {
        return sql.replaceAll("--[^\\n]*|/\\*[\\s\\S]*?\\*/", " ")
                .trim()
                .replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
    }
}