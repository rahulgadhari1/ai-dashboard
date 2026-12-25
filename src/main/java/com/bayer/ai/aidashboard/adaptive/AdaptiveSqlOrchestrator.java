package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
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
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class AdaptiveSqlOrchestrator {

    private static final Pattern MISSING_COL_PATTERN = Pattern.compile(
            "(?i)(?:column\\s+\"?([a-z0-9_.]+)\"?\\s+does not exist|unknown(?:\\s+unqualified)?\\s+column(?:\\s+reference)?\\s+'?([a-z0-9_.]+)'?)"
    );

    private static final Pattern PG_HINT_PATTERN = Pattern.compile(
            "(?i)Hint:\\s*([^\n]+)"
    );

    private static final Pattern CTE_PROJ_PATTERN = Pattern.compile(
            "(?i)Column\\s+([a-z0-9_.]+)\\s+is not projected by its CTE/derived table"
    );

    private static final Pattern CORRELATED_SUBQ_PATTERN = Pattern.compile(
            "(?i)Correlated subquery references outer alias '([a-z0-9_]+)'"
    );

    private static final Pattern UNDECLARED_ALIAS_PATTERN = Pattern.compile(
            "(?i)(?:undeclared table alias\\s+'([a-z0-9_]+)'|missing FROM-clause entry for table\\s+\"([a-z0-9_]+)\")"
    );

    private static final Pattern OUT_OF_SCOPE_CTE_REF_PATTERN = Pattern.compile(
            "(?i)out-of-scope alias '([a-z0-9_]+)' in cte '([a-z0-9_]+)'"
    );

    private static final Pattern TABLE_HINT_PATTERN = Pattern.compile(
            "(?i)\\(table\\s+([a-z0-9_]+)\\)"
    );

    private static final Pattern WINDOW_IN_WHERE_PATTERN = Pattern.compile(
            "(?is)\\bwhere\\b[^;]*\\b(?:rank|dense_rank|row_number|ntile)\\s*\\([^)]*\\)\\s*over\\s*\\("
    );

    private static final Pattern RANK_FN_PATTERN = Pattern.compile(
            "(?i)\\b(?:dense_rank|rank)\\s*\\("
    );

    private static final Pattern SET_OP_PATTERN = Pattern.compile(
            "(?i)\\b(?:union(?:\\s+all)?|intersect|except)\\b"
    );

    private static final Pattern TRAILING_ORDER_LIMIT_PATTERN = Pattern.compile(
            "(?is)^order\\s+by\\s+(.+?)\\s+limit\\s+(\\d+)\\s*$"
    );

    private static final Pattern EXPLICIT_TIME_REQUEST_PATTERN = Pattern.compile(
            "(?i)\\b(by\\s+(day|daily|week|weekly|month|monthly|quarter|quarterly|year|yearly)|"
                    + "over\\s+time|time\\s+series|trend|trends|per\\s+(day|week|month|quarter|year))\\b"
    );

    private static final int MAX_DIAGNOSTIC_CHARS = 1800;

    @Value("${dashboard.adaptive.max-attempts:2}")
    private int maxAttempts = 2;

    @Autowired(required = false)
    private GenericExpressionResolutionService expressionResolver;
    @Autowired(required = false)
    private AnalyticalExpressionSqlCompiler expressionCompiler;
    @Autowired(required = false)
    private AnalyticalRequirementExtractionService requirementExtractor;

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
    private final TemporalContractAdapter temporalContractAdapter;
    private final SqlPipelineGuard pipelineGuard;

    @Autowired
    public AdaptiveSqlOrchestrator(
            SchemaKnowledgeService knowledge,
            DatabaseConnectionRegistry connections,
            DialectRegistry dialects,
            SqlValidationGateway validation,
            SqlLearningRepository memory,
            GenericSemanticResolutionService semanticResolver,
            SemanticPlanPromptService semanticPrompts,
            SemanticConceptCoverageService conceptCoverage,
            StructuredAnalyticalIntentService structuredIntent,
            AnalyticalSqlAstValidator analyticalAst,
            SqlCandidateGenerator generator,
            @Nullable ObjectProvider<TemporalContractAdapter> temporalContractAdapterProvider,
            @Nullable ObjectProvider<SqlPipelineGuard> pipelineGuardProvider
    ) {
        this.knowledge = knowledge;
        this.connections = connections;
        this.dialects = dialects;
        this.validation = validation;
        this.memory = memory;
        this.semanticResolver = semanticResolver;
        this.semanticPrompts = semanticPrompts;
        this.conceptCoverage = conceptCoverage;
        this.structuredIntent = structuredIntent;
        this.analyticalAst = analyticalAst;
        this.generator = generator;
        this.temporalContractAdapter = temporalContractAdapterProvider == null
                ? new TemporalContractAdapter(new TemporalContractExtractor())
                : temporalContractAdapterProvider.getIfAvailable(
                () -> new TemporalContractAdapter(new TemporalContractExtractor()));
        this.pipelineGuard = pipelineGuardProvider == null
                ? new SqlPipelineGuard()
                : pipelineGuardProvider.getIfAvailable(SqlPipelineGuard::new);
    }

    public String generate(String connectionId, String question) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question required");
        }

        int effectiveMaxAttempts = Math.max(1, maxAttempts);
        long startNs = System.nanoTime();
        SchemaSnapshot snapshot = knowledge.current(connectionId);

        ResolvedAnalyticalRequest resolved = structuredIntent.enrich(
                semanticResolver.resolve(connectionId, question)
        );

        if (resolved.needsClarification()) {
            throw new IllegalArgumentException("Analytical request requires approved semantic definitions. "
                    + "Any newly proposed expressions remain PENDING and cannot be executed. "
                    + resolved.clarificationQuestion());
        }

        CompiledExpressionPlan expressionPlan = compileApprovedExpressions(resolved, snapshot);
        conceptCoverage.check(resolved, expressionPlan.sqlByTerm().keySet()).requireComplete();
        SemanticExpressionPreflight.requireValid(resolved);

        AnalyticalTemporalContract temporalContract = temporalContractAdapter.resolve(resolved);
        String requirements = semanticPrompts.build(resolved);

        boolean allowTimeExamples = temporalContract.requiresTimeBucketing()
                || !resolved.timeRequirements().isEmpty()
                || asksForTimeBreakdown(question);

        List examples = allowTimeExamples
                ? memory.verifiedExamplesForQuestion(
                connectionId,
                snapshot.fingerprint(),
                snapshot.dialect(),
                question,
                2
        )
                : List.of();

        List rawFailureHints = memory.recentFailureHints(
                connectionId,
                snapshot.fingerprint(),
                snapshot.dialect(),
                2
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
                : "Schema lessons (avoid repeating): " + String.join(" | ", uniqueHints);
        String diagnostic = schemaLessons;
        String lastFailure = "No candidate generated";
        String lastFailureStageOrType = null;
        Set<String> seenHashes = new HashSet<>();

        log.info(
                "Adaptive SQL generation started. connection={}, fingerprint={}, "
                        + "dimensions={}, measures={}, calculations={}, timeBuckets={}, lookbackWindows={}, examples={}, failureHints={}",
                connectionId,
                snapshot.fingerprint(),
                resolved.dimensions().size(),
                resolved.measures().size(),
                resolved.calculations().size(),
                temporalContract.timeBuckets().size(),
                temporalContract.lookbackWindows().size(),
                examples.size(),
                uniqueHints.size()
        );

        for (int attempt = 1; attempt <= effectiveMaxAttempts; attempt++) {
            SchemaSnapshot latestSnapshot = knowledge.current(connectionId);
            if (!latestSnapshot.fingerprint().equals(snapshot.fingerprint())) {
                throw new IllegalStateException("Schema changed during SQL generation");
            }

            log.info("Adaptive SQL generation attempt {}/{}", attempt, effectiveMaxAttempts);

            List attemptExamples = attempt == 1 ? examples : List.of();

            String sql = generator instanceof SpringAiSqlCandidateGenerator springGenerator
                    ? springGenerator.generateResolved(question, snapshot, resolved, requirements,
                            attemptExamples, diagnostic, expressionPlan)
                    : generator.generateResolved(question, snapshot, resolved, requirements,
                            attemptExamples, diagnostic);

            String normalizedSql = normalizeSqlCandidate(sql);
            String canonicalKey = canonicalSqlKey(normalizedSql);
            String candidateHash = sha256(canonicalKey);

            log.info("SQL candidate received. attempt={}, length={}, sha256={}",
                    attempt, normalizedSql.length(), candidateHash);

            if (!seenHashes.add(candidateHash)) {
                log.warn("Repeated SQL candidate detected; aborting retry loop. attempt={}, sha256={}, previousFailure={}",
                        attempt, candidateHash, lastFailure);
                break;
            }

            List<SqlPipelineIssue> guardIssues = pipelineGuard.check(snapshot, resolved, temporalContract, normalizedSql);
            SqlPipelineIssue fatalIssue = guardIssues.stream()
                    .filter(issue -> !issue.retryable())
                    .findFirst()
                    .orElse(null);

            if (fatalIssue != null) {
                String fatalMsg = formatPipelineIssue(fatalIssue);
                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question,
                        normalizedSql, "FAILED", fatalIssue.code().name(), fatalMsg);
                throw new IllegalStateException("Fatal SQL pipeline issue: " + fatalMsg);
            }

            if (!guardIssues.isEmpty()) {
                String issueSummary = guardIssues.stream()
                        .map(this::formatPipelineIssue)
                        .collect(Collectors.joining("; "));
                String categorySignature = "GUARD:" + guardIssues.get(0).code().name();
                lastFailure = "SQL guard failed: " + issueSummary;
                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question,
                        normalizedSql, "FAILED", guardIssues.get(0).code().name(), lastFailure);

                if (attempt > 1 && categorySignature.equals(lastFailureStageOrType)) {
                    log.warn("Repair stalled on identical guard issue; aborting. attempt={}, code={}",
                            attempt, guardIssues.get(0).code());
                    break;
                }
                lastFailureStageOrType = categorySignature;
                diagnostic = buildRepairDiagnostic(snapshot, schemaLessons, lastFailure);
                continue;
            }

            try {
                String validatedSql = validateAndPlanCandidate(
                        connectionId, snapshot, question, resolved, temporalContract, normalizedSql, attempt
                );
                log.info("SQL validation and database planning passed in {} ms. attempt={}, sha256={}",
                        elapsedMs(startNs), attempt, candidateHash);

                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, validatedSql, "PLANNED", null, null);
                // Approval requires independent semantic verification.
                return validatedSql;

            } catch (RuntimeException primaryEx) {
                if (isMissingRankFunctionError(primaryEx.getMessage())) {
                    String wrappedSql = wrapTopOrderLimitWithDenseRank(normalizedSql);
                    if (wrappedSql != null && !wrappedSql.equals(normalizedSql)) {
                        try {
                            log.info("Attempting deterministic DENSE_RANK CTE wrap for plain ranking validator. attempt={}", attempt);
                            analyticalAst.validate(resolved, temporalContract, snapshot, wrappedSql);
                            String validatedWrapped = validateAndPlanCandidate(
                                    connectionId, snapshot, question, resolved, temporalContract, wrappedSql, attempt
                            );
                            log.info("Deterministic DENSE_RANK CTE wrap passed in {} ms. attempt={}",
                                    elapsedMs(startNs), attempt);

                            recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, validatedWrapped, "PLANNED", null, null);
                            // Approval requires independent semantic verification.
                            return validatedWrapped;
                        } catch (RuntimeException wrapEx) {
                            log.warn("Deterministic DENSE_RANK CTE wrap failed validation/planning: {}", wrapEx.getMessage());
                        }
                    }
                }

                String currentFailure = "SQL validation failed: " + primaryEx.getMessage();
                String categorySignature = primaryEx.getClass().getName() + ":" + normalizeFailureCategory(primaryEx.getMessage());
                if (attempt > 1 && categorySignature.equals(lastFailureStageOrType)) {
                    log.warn("Repair stalled on identical validation category; aborting. attempt={}", attempt);
                    lastFailure = currentFailure;
                    break;
                }
                lastFailureStageOrType = categorySignature;
                lastFailure = currentFailure;
                diagnostic = buildRepairDiagnostic(snapshot, schemaLessons, currentFailure)
                        + "\nPREVIOUS_INVALID_SQL (rewrite, do not repeat):\n"
                        + normalizedSql.substring(0, Math.min(normalizedSql.length(), 5000));

                log.warn("SQL validation failed. attempt={}, sha256={}, type={}, reason={} | sql={}",
                        attempt, candidateHash, primaryEx.getClass().getSimpleName(), primaryEx.getMessage(), normalizedSql);
                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, normalizedSql, "FAILED", null, currentFailure);
            }
        }

        throw new IllegalStateException(
                "No valid SQL after attempts (elapsed=" + elapsedMs(startNs) + "ms). Last failure: " + lastFailure
        );
    }

    private CompiledExpressionPlan compileApprovedExpressions(ResolvedAnalyticalRequest request,
                                                              SchemaSnapshot snapshot) {
        if (expressionResolver == null || expressionCompiler == null || requirementExtractor == null)
            return CompiledExpressionPlan.empty(request);
        List<String> catalog = new java.util.ArrayList<>();
        for (var b : request.measures()) catalog.add(b.businessTerm());
        for (var c : request.calculations()) catalog.add(c.businessTerm());
        var requirements = requirementExtractor.extract(request.originalQuestion(), catalog);
        Set<String> required = new LinkedHashSet<>(requirements.calculations());
        for (String measure : requirements.measures()) {
            boolean bound = request.measures().stream().anyMatch(b -> b.businessTerm().equalsIgnoreCase(measure));
            if (!bound) required.add(measure);
        }
        if (required.isEmpty()) return CompiledExpressionPlan.empty(request);
        var resolution = expressionResolver.resolve(request.connectionId(), request.schemaFingerprint(),
                required, request.measures());
        resolution.requireComplete();
        java.util.Map<String, ResolvedAnalyticalRequest.Binding> bindings = new java.util.LinkedHashMap<>();
        for (var binding : request.measures()) bindings.put(binding.businessTerm(), binding);
        java.util.Map<String, String> compiled = new java.util.LinkedHashMap<>();
        for (var entry : resolution.resolved().entrySet()) {
            compiled.put(entry.getKey(), expressionCompiler.compile(entry.getValue(), bindings, java.util.Map.of()));
        }
        return new CompiledExpressionPlan(request.connectionId(), snapshot.fingerprint(), compiled);
    }

    private String formatPipelineIssue(SqlPipelineIssue issue) {
        return issue.code() + " [" + issue.stage() + "]: " + issue.message();
    }

    private boolean asksForTimeBreakdown(String question) {
        return question != null && EXPLICIT_TIME_REQUEST_PATTERN.matcher(question).find();
    }

    private String validateAndPlanCandidate(
            String connectionId,
            SchemaSnapshot snapshot,
            String question,
            ResolvedAnalyticalRequest resolved,
            AnalyticalTemporalContract temporalContract,
            String sql,
            int attempt
    ) {
        preValidateCandidate(sql);

        log.info("Running analytical AST validation. attempt={}", attempt);
        analyticalAst.validate(resolved, temporalContract, snapshot, sql);
        log.info("Analytical AST validation passed. attempt={}", attempt);

        if (validation instanceof ExistingSqlValidationGateway existing) {
            existing.validateWithQuestion(connectionId, snapshot, question, sql);
        } else {
            validation.validate(connectionId, snapshot, sql);
            try (Connection connection = connections.get(connectionId).getConnection()) {
                dialects.require(connection.getMetaData().getDatabaseProductName())
                        .plan(connection, sql);
            } catch (SQLException ex) {
                throw new IllegalArgumentException(
                        "Database planning failed [SQLSTATE=" + ex.getSQLState() + "]: " + ex.getMessage(), ex
                );
            }
        }
        return sql;
    }

    private boolean isMissingRankFunctionError(String message) {
        return message != null && message.toLowerCase(Locale.ROOT).contains("rank or dense_rank");
    }

    private String wrapTopOrderLimitWithDenseRank(String sql) {
        if (sql == null || sql.isBlank() || RANK_FN_PATTERN.matcher(sql).find() || SET_OP_PATTERN.matcher(sql).find()) {
            return null;
        }
        int topLevelDepth = 0;
        int lastOrderIdx = -1;
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;

        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '\'' && !inDoubleQuote) {
                inSingleQuote = !inSingleQuote;
                continue;
            }
            if (ch == '"' && !inSingleQuote) {
                inDoubleQuote = !inDoubleQuote;
                continue;
            }
            if (inSingleQuote || inDoubleQuote) continue;
            if (ch == '(') topLevelDepth++;
            else if (ch == ')') topLevelDepth = Math.max(0, topLevelDepth - 1);
            else if (topLevelDepth == 0 && regionMatchesWord(sql, i, "order") && hasNextWord(sql, i + 5, "by")) {
                lastOrderIdx = i;
            }
        }
        if (lastOrderIdx < 0) return null;

        String prefix = sql.substring(0, lastOrderIdx).stripTrailing();
        String tailCollapsed = sql.substring(lastOrderIdx).replaceAll("\\s+", " ").trim();
        Matcher matcher = TRAILING_ORDER_LIMIT_PATTERN.matcher(tailCollapsed);
        if (!matcher.matches()) return null;

        String orderClause = matcher.group(1).trim();
        String limitValue = matcher.group(2).trim();
        String upperPrefix = prefix.toUpperCase(Locale.ROOT);
        if (upperPrefix.startsWith("WITH ")) {
            int lastCteClose = findLastTopLevelCloseParen(prefix);
            if (lastCteClose < 0) return null;
            String cteHeader = prefix.substring(0, lastCteClose + 1);
            String outerSelect = prefix.substring(lastCteClose + 1).strip();
            if (!outerSelect.toUpperCase(Locale.ROOT).startsWith("SELECT ")) return null;
            return cteHeader + ", ranked_base AS (\n"
                    + "    SELECT base_q.*, DENSE_RANK() OVER (ORDER BY " + orderClause + ") AS rnk\n"
                    + "    FROM (" + outerSelect + ") base_q\n"
                    + ")\nSELECT * FROM ranked_base WHERE rnk <= " + limitValue + " ORDER BY rnk";
        }
        return "WITH ranked_base AS (\n"
                + "    SELECT base_q.*, DENSE_RANK() OVER (ORDER BY " + orderClause + ") AS rnk\n"
                + "    FROM (" + prefix + ") base_q\n"
                + ")\nSELECT * FROM ranked_base WHERE rnk <= " + limitValue + " ORDER BY rnk";
    }

    private int findLastTopLevelCloseParen(String text) {
        int depth = 0;
        int lastClose = -1;
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\'' && !inDouble) inSingle = !inSingle;
            else if (ch == '"' && !inSingle) inDouble = !inDouble;
            if (inSingle || inDouble) continue;
            if (ch == '(') depth++;
            else if (ch == ')') {
                depth--;
                if (depth == 0) lastClose = i;
            }
        }
        return lastClose;
    }

    private boolean regionMatchesWord(String text, int index, String word) {
        int end = index + word.length();
        if (end > text.length() || !text.regionMatches(true, index, word, 0, word.length())) return false;
        boolean prevOk = index == 0 || (!Character.isLetterOrDigit(text.charAt(index - 1)) && text.charAt(index - 1) != '_');
        boolean nextOk = end == text.length() || (!Character.isLetterOrDigit(text.charAt(end)) && text.charAt(end) != '_');
        return prevOk && nextOk;
    }

    private boolean hasNextWord(String text, int fromIndex, String word) {
        int i = fromIndex;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) i++;
        return regionMatchesWord(text, i, word);
    }

    private void preValidateCandidate(String sql) {
        if (WINDOW_IN_WHERE_PATTERN.matcher(sql).find()) {
            throw new IllegalArgumentException("Window functions are not allowed inside WHERE");
        }
    }

    private String normalizeFailureCategory(String message) {
        if (message == null) return "";
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("time bucketing")) return "time_bucketing";
        if (lower.contains("rank or dense_rank")) return "missing_rank_fn";
        if (lower.contains("fact-to-fact") || lower.contains("multiplication")) return "fact_multiplication";
        if (lower.contains("date-interval") || (lower.contains("operator does not exist") && lower.contains("interval"))) {
            return "date_interval_type_mismatch";
        }
        if (lower.contains("scalar subquery in comparison/between")) return "scalar_subquery_predicate";
        if (lower.contains("unverified join predicate")) return "invalid_join_predicate";

        Matcher subqMatcher = CORRELATED_SUBQ_PATTERN.matcher(message);
        if (subqMatcher.find()) {
            return "correlated_subquery:" + subqMatcher.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher cteProjMatcher = CTE_PROJ_PATTERN.matcher(message);
        if (cteProjMatcher.find()) {
            return "cte_missing_proj:" + cteProjMatcher.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher cteRefMatcher = OUT_OF_SCOPE_CTE_REF_PATTERN.matcher(message);
        if (cteRefMatcher.find()) {
            return "out_of_scope_cte_ref:"
                    + cteRefMatcher.group(2).toLowerCase(Locale.ROOT)
                    + "." + cteRefMatcher.group(1).toLowerCase(Locale.ROOT);
        }
        Matcher aliasMatcher = UNDECLARED_ALIAS_PATTERN.matcher(message);
        if (aliasMatcher.find()) {
            String alias = firstNonNullGroup(aliasMatcher, 1, 2);
            if (alias != null) return "undeclared_alias:" + alias.toLowerCase(Locale.ROOT);
        }
        Matcher colMatcher = MISSING_COL_PATTERN.matcher(message);
        if (colMatcher.find()) {
            String ref = firstNonNullGroup(colMatcher, 1, 2);
            if (ref != null) return "missing_col:" + ref.toLowerCase(Locale.ROOT);
        }
        if (lower.contains("does not exist") || lower.contains("planning failed") || lower.contains("unknown column")) {
            return "missing_or_out_of_scope_column";
        }
        return lower.replaceAll("\\s+", " ").trim();
    }

    private String buildRepairDiagnostic(SchemaSnapshot snapshot, String schemaLessons, String currentFailure) {
        StringBuilder sb = new StringBuilder();
        String safeFailure = currentFailure == null ? "" : currentFailure;
        String lower = safeFailure.toLowerCase(Locale.ROOT);

        if (lower.contains("scalar subquery in comparison/between")) {
            sb.append("FORBIDDEN_SCALAR_SUBQUERY: Never use (SELECT ...) inside =, <, >, or BETWEEN; use explicit CTE joins. ");
        }

        Matcher subqMatcher = CORRELATED_SUBQ_PATTERN.matcher(safeFailure);
        if (subqMatcher.find()) {
            sb.append("FORBIDDEN_CORRELATED_SUBQUERY: Replace scalar subqueries referencing '")
                    .append(subqMatcher.group(1)).append("' with explicit CTE joins. ");
        }

        Matcher cteProjMatcher = CTE_PROJ_PATTERN.matcher(safeFailure);
        if (cteProjMatcher.find()) {
            sb.append("FORBIDDEN_CTE_REF: '").append(cteProjMatcher.group(1))
                    .append("' is not projected by its CTE; project it inside the CTE or join the source table directly. ");
        }

        Matcher cteRefMatcher = OUT_OF_SCOPE_CTE_REF_PATTERN.matcher(safeFailure);
        if (cteRefMatcher.find()) {
            sb.append("FORBIDDEN_CORRELATION: Do not reference '").append(cteRefMatcher.group(1))
                    .append("' inside CTE '").append(cteRefMatcher.group(2))
                    .append("'. Move date/range filtering to the outer query or join the CTE explicitly. ");
        }

        Matcher aliasMatcher = UNDECLARED_ALIAS_PATTERN.matcher(safeFailure);
        if (aliasMatcher.find()) {
            String badAlias = firstNonNullGroup(aliasMatcher, 1, 2);
            if (badAlias != null) {
                sb.append("FORBIDDEN_ALIAS: ").append(badAlias)
                        .append(" is not declared in FROM/JOIN. Use the exact alias declared in the FROM/JOIN clause. ");
            }
        }

        Matcher badColMatcher = MISSING_COL_PATTERN.matcher(safeFailure);
        if (badColMatcher.find()) {
            String badRef = firstNonNullGroup(badColMatcher, 1, 2);
            if (badRef != null) {
                sb.append("FORBIDDEN_REF: ").append(badRef).append(" does not exist. ");
            }
        }

        Matcher hintMatcher = PG_HINT_PATTERN.matcher(safeFailure);
        if (hintMatcher.find()) {
            sb.append("DB_HINT: ").append(hintMatcher.group(1).trim()).append(". ");
        }

        Matcher tableHintMatcher = TABLE_HINT_PATTERN.matcher(safeFailure);
        String targetTable = tableHintMatcher.find() ? tableHintMatcher.group(1).toLowerCase(Locale.ROOT) : null;

        if (lower.contains("time bucketing")) {
            sb.append("MANDATORY FIX: Remove DATE_TRUNC/EXTRACT from GROUP BY and SELECT projections; keep date predicates only in WHERE/CASE. ");
        }
        if (lower.contains("date-interval") || (lower.contains("operator does not exist") && lower.contains("interval"))) {
            sb.append("MANDATORY FIX: Compare DATE columns against CURRENT_DATE +/- INTERVAL 'N days' (never date - CURRENT_DATE < INTERVAL). ");
        }
        if (lower.contains("fact-to-fact") || lower.contains("multiplication")) {
            sb.append("MANDATORY FIX: Pre-aggregate each fact source in separate CTEs before joining; avoid correlated subqueries in WHERE. ");
        }
        if (lower.contains("unverified join predicate")) {
            sb.append("MANDATORY FIX: Join only via ALLOWED_JOINS (or matching *_id keys when NONE). ");
        }
        if (lower.contains("missing grouping concept")) {
            sb.append("MANDATORY FIX: Include every requested grouping concept (or its *_id / *_name column) in CTE GROUP BY and final SELECT. ");
        }
        if (lower.contains("does not exist") || lower.contains("planning failed") || lower.contains("unknown column")) {
            sb.append("MANDATORY FIX: Use ONLY exact table.column pairs from ALLOWED_COLUMNS. If a fact source lacks a requested dimension, aggregate that source at its own valid grain and bridge via ALLOWED_JOINS. ");
            if (snapshot != null && snapshot.tables() != null) {
                String compactCols = snapshot.tables().stream()
                        .filter(t -> targetTable == null || (t.name() != null && t.name().equalsIgnoreCase(targetTable)))
                        .limit(targetTable == null ? 10 : 1)
                        .map(t -> t.name() + "(" + (t.columns() == null ? "" : t.columns().stream()
                                .map(SchemaSnapshot.ColumnInfo::name)
                                .collect(Collectors.joining(","))) + ")")
                        .collect(Collectors.joining("; "));
                if (!compactCols.isBlank()) {
                    sb.append("Valid columns: ").append(compactCols).append(". ");
                }
            }
        }
        if (schemaLessons != null && !schemaLessons.isBlank()) {
            sb.append(schemaLessons);
        }
        if (!safeFailure.isBlank()) {
            if (!sb.isEmpty()) sb.append(" | ");
            sb.append("Latest error: ").append(safeFailure);
        }
        String result = sb.toString();
        return result.length() <= MAX_DIAGNOSTIC_CHARS
                ? result
                : result.substring(0, MAX_DIAGNOSTIC_CHARS) + "...";
    }

    private String firstNonNullGroup(Matcher matcher, int first, int second) {
        String g1 = matcher.group(first);
        if (g1 != null && !g1.isBlank()) return g1;
        String g2 = matcher.group(second);
        return (g2 != null && !g2.isBlank()) ? g2 : null;
    }

    private String canonicalSqlKey(String sql) {
        return sql.replaceAll("--[^\\n]*|/\\*[\\s\\S]*?\\*/", " ")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    private void approveSafely(String connectionId, String fingerprint, String dialect, String question, String sql) {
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
            memory.record(connectionId, fingerprint, dialect, question, sql, status, sqlState, diagnostic);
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
            throw new IllegalArgumentException("Multiple SQL statements or internal statement separators are not allowed");
        }
        return normalized;
    }

    private long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
