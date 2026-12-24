package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.Exception.AnalyticalClarificationException;
import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class LlmService {
    private static final int MAX_REPAIR_ATTEMPTS = 1;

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
            throw new IllegalArgumentException("Empty question");
        }

        long startNs = System.nanoTime();
        final AnalyticalPlan plan = analyticalPlanResolutionService.resolve(analyticalPlanningService.plan(question));
        if (plan.needsClarification()) {
            throw new AnalyticalClarificationException(plan.clarificationQuestion());
        }

        String prompt = "SCHEMA:\n" + schemaGroundingService.verifiedSchema()
                + "\nJOINS:\n" + joinGraphService.buildJoinGuidancePrompt()
                + "\nGUIDANCE:\n" + analyticsPatternService.buildAnalyticsGuidance(question)
                + "\nPLAN:\n" + plan.requirementsText()
                + "\nQUESTION:\n" + question
                + "\nReturn one PostgreSQL SELECT. SQL only.";

        String sql = clean(chatClient.prompt()
                .system("Generate one valid PostgreSQL SELECT using only verified tables, joins, and measures.")
                .user(prompt)
                .call()
                .content());

        Set<String> seenSql = new HashSet<>();
        seenSql.add(key(sql));
        String previousErrorSig = null;

        for (int attempt = 0; attempt <= MAX_REPAIR_ATTEMPTS; attempt++) {
            sql = sqlSafetyService.validateAndFix(sql);
            List errors = validate(sql, plan);

            if (errors.isEmpty()) {
                Integer n = topLimit(question);
                if (n != null) {
                    sql = sqlSafetyService.enforceLimit(sql, n);
                } else if (!question.toLowerCase(Locale.ROOT).matches("(?s).*\\b(all|each|every|entire)\\b.*")) {
                    sql = sqlSafetyService.enforceLimit(sql, 100);
                }
                sql = sqlSafetyService.validateAndFix(sql);
                List postLimitErrors = validate(sql, plan);
                if (postLimitErrors.isEmpty()) {
                    log.info("Legacy SQL succeeded in {} ms (attempts={})", elapsedMs(startNs), attempt);
                    return sql;
                }
                errors = postLimitErrors;
            }

            String errorSig = String.join("|", new TreeSet<>(errors.stream().map(Object::toString).toList()));
            if (attempt > 0 && errorSig.equals(previousErrorSig)) {
                throw new SqlRepairService.SqlRepairStalledException("SQL repair stalled on identical errors: " + errors);
            }
            previousErrorSig = errorSig;

            if (attempt == MAX_REPAIR_ATTEMPTS) {
                throw new IllegalStateException("SQL invalid after repairs: " + errors);
            }

            String deterministic = deterministicSqlRepairService.repair(sql, errors, plan);
            if (deterministic != null && seenSql.add(key(deterministic))) {
                sql = deterministic;
                continue;
            }

            List<String> enrichedErrors = new ArrayList<>(errors);
            if (errors.stream().anyMatch(e -> String.valueOf(e).contains("RANK or DENSE_RANK"))) {
                enrichedErrors.add("Compute DENSE_RANK() or RANK() inside a CTE and filter rank <= N outside.");
            }

            String repaired = clean(sqlRepairService.repairSql(sql, enrichedErrors, plan));
            if (!seenSql.add(key(repaired))) {
                throw new SqlRepairService.SqlRepairStalledException("Repeated SQL candidate");
            }
            sql = repaired;
        }

        throw new IllegalStateException("SQL generation failed");
    }

    private List validate(String sql, AnalyticalPlan plan) {
        List errors = new ArrayList();
        for (ValidationResult r : List.of(
                sqlScopeValidator.validate(sql),
                sqlMetadataValidator.validate(sql),
                sqlAggregationValidator.validate(sql),
                sqlAnalyticsSemanticValidator.validate(plan, sql)
        )) {
            if (!r.isValid()) errors.addAll(r.getErrors());
        }
        if (errors.isEmpty()) {
            ValidationResult execution = sqlExecutionValidator.validate(sql);
            if (!execution.isValid()) errors.addAll(execution.getErrors());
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
        return clean(s).replaceAll("--[^\\n]*|/\\*[\\s\\S]*?\\*/", " ").replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}