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
        String response = chatClient.prompt()
                .system("Repair one read-only SQL SELECT. Preserve only requested measures. "
                        + "Resolve aliases in their query scopes. Use schema-supported physical objects. "
                        + "Do not invent foreign keys. Aggregate independent fact sources before joining. "
                        + "If a physical table is invalid, remove it and resolve the requested dimensions "
                        + "from actual column owners. Never preserve nonexistent tables. "
                        + "Use verified intermediate joins where appropriate. Return SQL only.")
                .user("REQUIREMENTS:\n" + requirements + "\nERRORS:\n" + String.join("\n", errors)
                        + "\nINVALID SQL:\n" + sql + "\nDATABASE METADATA:\n"
                        + schemaGroundingService.verifiedSchema() + "\nJOIN GUIDANCE:\n"
                        + joinGraphService.buildJoinGuidancePrompt())
                .call().content();
        if (response == null || response.isBlank()) throw new IllegalStateException("SQL repair returned empty response");
        String candidate = sqlSafetyService.validateAndFix(response.replaceAll("(?i)```sql", "")
                .replace("```", "").trim());
        if (canonical(candidate).equals(canonical(sql)))
            throw new IllegalStateException("SQL repair made no progress: " + errors);
        return candidate;
    }
    private String canonical(String sql) { return sql.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT); }
}
