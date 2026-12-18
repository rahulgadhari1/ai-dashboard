package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.Exception.AnalyticalClarificationException;
import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.*;

@Service
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class LlmService {
    private final ChatClient chatClient;
    private final SchemaMetadataService schemaMetadataService;
    private final JoinGraphService joinGraphService;
    private final SqlMetadataValidator sqlMetadataValidator;
    private final SqlRepairService sqlRepairService;
    private final AnalyticsPatternService analyticsPatternService;
    private final SqlSafetyService sqlSafetyService;
    private final SqlScopeValidator sqlScopeValidator;
    private final SqlAnalyticsSemanticValidator sqlAnalyticsSemanticValidator;
    private final AnalyticalPlanningService analyticalPlanningService;
    private final AnalyticalPlanResolutionService analyticalPlanResolutionService;
    private final SqlAggregationValidator sqlAggregationValidator;
    private final SqlExecutionValidator sqlExecutionValidator;
    private final SchemaGroundingService schemaGroundingService;
    private final DeterministicSqlRepairService deterministicSqlRepairService;

    public String generateSql(String question) {
        if (question == null || question.isBlank()) {
            log.warn("Rejected empty or blank SQL generation question");
            throw new IllegalArgumentException("Empty question");
        }

        log.info("Starting SQL generation for question='{}'", question);
        final AnalyticalPlan plan = analyticalPlanResolutionService.resolve(analyticalPlanningService.plan(question));
        if (plan.needsClarification()) {
            log.info("Analytical plan requires clarification for question='{}': {}", question, plan.clarificationQuestion());
            throw new AnalyticalClarificationException(plan.clarificationQuestion());
        }

        String prompt = "SCHEMA:\n" + schemaGroundingService.verifiedSchema()
                + "\nJOINS:\n" + joinGraphService.buildJoinGuidancePrompt()
                + "\nGUIDANCE:\n" + analyticsPatternService.buildAnalyticsGuidance(question)
                + "\nPLAN:\n" + plan.requirementsText()
                + "\nQUESTION:\n" + question
                + "\nReturn one PostgreSQL SELECT. Use only authorized measures; aggregate facts separately; preserve aliases and scope. SQL only.";

        log.debug("Sending SQL generation prompt to ChatClient for question='{}'", question);
        String sql = clean(chatClient.prompt()
                .system("Generate PostgreSQL SELECT only, with verified joins and no invented measures.")
                .user(prompt)
                .call()
                .content());

        Set seen = new HashSet();
        for (int attempt = 0; attempt <= 3; attempt++) {
            log.debug("SQL validation/repair iteration attempt={}/3", attempt);
            sql = sqlSafetyService.validateAndFix(sql);

            if (!seen.add(key(sql))) {
                log.warn("Repeated SQL candidate detected at attempt={}: {}", attempt, sql);
                throw new IllegalStateException("Repeated SQL candidate");
            }

            List errors = validate(sql, plan);
            if (errors.isEmpty()) {
                Integer n = topLimit(question);
                if (n != null) {
                    sql = sqlSafetyService.enforceLimit(sql, n);
                    log.debug("Enforced explicit TOP limit={} on SQL", n);
                } else if (!question.toLowerCase(Locale.ROOT).matches("(?s).*\\b(all|each|every|entire)\\b.*")) {
                    sql = sqlSafetyService.enforceLimit(sql, 100);
                    log.debug("Enforced default limit=100 on SQL");
                }
                sql = sqlSafetyService.validateAndFix(sql);
                List postLimitErrors = validate(sql, plan);
                if (postLimitErrors.isEmpty()) {
                    log.info("SQL generation succeeded after {} repair attempt(s)", attempt);
                    log.debug("Final validated SQL: {}", sql);
                    return sql;
                }
                log.warn("Post-limit validation failed at attempt={}: {}", attempt, postLimitErrors);
                errors = postLimitErrors;
            } else {
                log.warn("SQL validation failed at attempt={}: {}", attempt, errors);
            }

            if (attempt == 3) {
                log.error("SQL remained invalid after max repair attempts. errors={}", errors);
                throw new IllegalStateException("SQL invalid after repairs: " + errors);
            }

            String deterministic = deterministicSqlRepairService.repair(sql, errors, plan);
            if (deterministic != null && !key(deterministic).equals(key(sql)) && !seen.contains(key(deterministic))) {
                log.info("Applied deterministic SQL repair at attempt={}", attempt);
                sql = deterministic;
                continue;
            }

            log.info("Invoking LLM SQL repair service at attempt={}", attempt);
            sql = clean(sqlRepairService.repairSql(sql, errors, plan));
        }

        log.error("Exhausted SQL generation loop without returning a valid query for question='{}'", question);
        throw new IllegalStateException("SQL generation failed");
    }

    private List validate(String sql, AnalyticalPlan plan) {
        List errors = new ArrayList();
        ValidationResult a = sqlScopeValidator.validate(sql);
        ValidationResult b = sqlMetadataValidator.validate(sql);
        ValidationResult c = sqlAggregationValidator.validate(sql);
        ValidationResult d = sqlAnalyticsSemanticValidator.validate(plan, sql);

        for (Object rObj : List.of(a, b, c, d)) {
            ValidationResult r = (ValidationResult) rObj;
            if (!r.isValid()) {
                errors.addAll(r.getErrors());
            }
        }

        if (errors.isEmpty()) {
            ValidationResult execution = sqlExecutionValidator.validate(sql);
            if (!execution.isValid()) {
                log.warn("SQL execution validation failed: {}", execution.getErrors());
                errors.addAll(execution.getErrors());
            }
        }

        return new ArrayList(new LinkedHashSet(errors));
    }

    private Integer topLimit(String q) {
        Matcher m = Pattern.compile("(?i)\\btop\\s+(\\d{1,5})\\b").matcher(q);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private String clean(String s) {
        return s == null ? "" : s.replaceAll("(?i)```sql", "").replace("```", "").trim().replaceFirst(";+\\s*$", "");
    }

    private String key(String s) {
        return clean(s).replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}