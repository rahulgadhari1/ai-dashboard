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
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

    private static final Pattern TABLE_IN_COL_ERR_PATTERN = Pattern.compile(
            "(?i)unknown column reference\\s+([a-z0-9_]+)\\.([a-z0-9_]+)\\s*\\(table\\s+([a-z0-9_]+)\\)"
    );

    private static final Pattern UNVERIFIED_JOIN_PATTERN = Pattern.compile(
            "(?i)unverified join predicate:\\s*([^;\\n]+)"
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

    private static final int MAX_DIAGNOSTIC_CHARS = 2800;
    private static final long REQ_CACHE_TTL_SEC = 180L;

    private record CachedRequirements(AnalyticalRequirementExtractionService.Requirements req, long expiresAtSec) {}

    private final Map<String, CachedRequirements> requirementsCache = new ConcurrentHashMap<>();

    @Value("${dashboard.adaptive.max-attempts:2}")
    private int maxAttempts = 2;

    @Value("${dashboard.adaptive.require-all-calculation-expressions:false}")
    private boolean requireAllCalculationExpressions = false;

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
            throw new com.bayer.ai.aidashboard.Exception.AnalyticalClarificationException(
                    "Analytical request requires approved semantic definitions. "
                            + "Any newly proposed expressions remain PENDING and cannot be executed. "
                            + resolved.clarificationQuestion()
            );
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
        boolean duplicateEscalated = false;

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
            String attemptDiagnostic = attempt == 1
                    ? diagnostic
                    : diagnostic + "\nRETRY_NONCE: attempt=" + attempt
                    + " (drop unverified join predicates, omit forbidden columns from SELECT/GROUP BY/JOIN/WHERE, and join the owning table from COLUMN_OWNERS via ALLOWED_JOINS)";

            String sql;
            try {
                sql = generator instanceof SpringAiSqlCandidateGenerator springGenerator
                        ? springGenerator.generateResolved(question, snapshot, resolved, requirements,
                        attemptExamples, attemptDiagnostic, expressionPlan)
                        : generator.generateResolved(question, snapshot, resolved, requirements,
                        attemptExamples, attemptDiagnostic);
            } catch (IllegalStateException unresolvedEx) {
                if (unresolvedEx.getMessage() != null && unresolvedEx.getMessage().contains("returned UNRESOLVED")) {
                    String currentFailure = dedupeFailureMessage("Generator abstained with UNRESOLVED: " + unresolvedEx.getMessage());
                    String categorySignature = "UNRESOLVED:" + normalizeFailureCategory(unresolvedEx.getMessage());
                    lastFailure = currentFailure;
                    recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question,
                            "UNRESOLVED", "FAILED", "UNRESOLVED", currentFailure);
                    if (attempt > 1 && categorySignature.equals(lastFailureStageOrType)) {
                        log.warn("Abstention repeated across attempts; aborting. attempt={}", attempt);
                        break;
                    }
                    lastFailureStageOrType = categorySignature;
                    diagnostic = buildRepairDiagnostic(snapshot, "", currentFailure)
                            + "\nABSTENTION_FIX: Bridge disconnected sources via shared *_id keys in explicit CTEs, "
                            + "or aggregate each bound fact source at its compatible grain using only ALLOWED_COLUMNS.";
                    log.warn("SQL generator returned UNRESOLVED on attempt {}/{}; retrying with diagnostic",
                            attempt, effectiveMaxAttempts);
                    continue;
                }
                throw unresolvedEx;
            }

            String normalizedSql = normalizeSqlCandidate(sql);
            String canonicalKey = canonicalSqlKey(normalizedSql);
            String candidateHash = sha256(canonicalKey);

            log.info("SQL candidate received. attempt={}, length={}, sha256={}",
                    attempt, normalizedSql.length(), candidateHash);

            if (!seenHashes.add(candidateHash)) {
                if (!duplicateEscalated && attempt < effectiveMaxAttempts) {
                    duplicateEscalated = true;
                    diagnostic = buildRepairDiagnostic(snapshot, "", lastFailure)
                            + "\nDUPLICATE_REWRITE_MODE: Candidate sha256=" + candidateHash
                            + " repeated an invalidated CTE/join plan. Remove unverified JOIN clauses and "
                            + "forbidden predicates; join the owning table from COLUMN_OWNERS via ALLOWED_JOINS."
                            + "\nPREVIOUS_INVALID_SQL (do not repeat):\n"
                            + normalizedSql.substring(0, Math.min(normalizedSql.length(), 4000));
                    log.warn("Repeated SQL candidate detected; escalating rewrite once. attempt={}, sha256={}, previousFailure={}",
                            attempt, candidateHash, lastFailure);
                    continue;
                }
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
                lastFailure = dedupeFailureMessage("SQL guard failed: " + issueSummary);
                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question,
                        normalizedSql, "FAILED", guardIssues.get(0).code().name(), lastFailure);

                if (attempt > 1 && categorySignature.equals(lastFailureStageOrType)) {
                    log.warn("Repair stalled on identical guard issue; aborting. attempt={}, code={}",
                            attempt, guardIssues.get(0).code());
                    break;
                }
                lastFailureStageOrType = categorySignature;
                diagnostic = buildRepairDiagnostic(snapshot, "", lastFailure);
                continue;
            }

            try {
                String validatedSql = validateAndPlanCandidate(
                        connectionId, snapshot, question, resolved, temporalContract, normalizedSql, attempt
                );
                log.info("SQL validation and database planning passed in {} ms. attempt={}, sha256={}",
                        elapsedMs(startNs), attempt, candidateHash);

                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, validatedSql, "PLANNED", null, null);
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
                            return validatedWrapped;
                        } catch (RuntimeException wrapEx) {
                            log.warn("Deterministic DENSE_RANK CTE wrap failed validation/planning: {}", wrapEx.getMessage());
                        }
                    }
                }

                String currentFailure = dedupeFailureMessage("SQL validation failed: " + primaryEx.getMessage());
                String categorySignature = primaryEx.getClass().getName() + ":" + normalizeFailureCategory(primaryEx.getMessage());
                if (attempt > 1 && categorySignature.equals(lastFailureStageOrType)) {
                    log.warn("Repair stalled on identical validation category; aborting. attempt={}", attempt);
                    lastFailure = currentFailure;
                    break;
                }
                lastFailureStageOrType = categorySignature;
                lastFailure = currentFailure;
                diagnostic = buildRepairDiagnostic(snapshot, "", currentFailure)
                        + "\nPREVIOUS_INVALID_SQL (rewrite, do not repeat):\n"
                        + normalizedSql.substring(0, Math.min(normalizedSql.length(), 4000));

                log.warn("SQL validation failed. attempt={}, sha256={}, type={}, reason={} | sql={}",
                        attempt, candidateHash, primaryEx.getClass().getSimpleName(), currentFailure, normalizedSql);
                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, normalizedSql, "FAILED", null, currentFailure);
            }
        }

        throw new IllegalStateException(
                "No valid SQL after attempts (elapsed=" + elapsedMs(startNs) + "ms). Last failure: " + lastFailure
        );
    }

    private CompiledExpressionPlan compileApprovedExpressions(ResolvedAnalyticalRequest request,
                                                              SchemaSnapshot snapshot) {
        if (expressionResolver == null || expressionCompiler == null || requirementExtractor == null) {
            return CompiledExpressionPlan.empty(request);
        }
        List<String> catalog = new ArrayList<>();
        for (var b : request.measures()) catalog.add(b.businessTerm());
        for (var c : request.calculations()) catalog.add(c.businessTerm());

        AnalyticalRequirementExtractionService.Requirements requirements = extractRequirementsCached(request, catalog);

        Set<String> boundMeasureKeys = request.measures().stream()
                .map(b -> b.businessTerm() == null ? "" : b.businessTerm().trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());

        Set<String> requiredCalculations = new LinkedHashSet<>();
        for (String calc : requirements.calculations()) {
            String clean = AnalyticalRequirementExtractionService.sanitizeConceptTerm(calc);
            if (!clean.isBlank()) requiredCalculations.add(clean);
        }

        Set<String> candidateExpressions = new LinkedHashSet<>(requiredCalculations);
        for (String measure : requirements.measures()) {
            String clean = AnalyticalRequirementExtractionService.sanitizeConceptTerm(measure);
            if (!clean.isBlank() && !boundMeasureKeys.contains(clean.toLowerCase(Locale.ROOT))) {
                candidateExpressions.add(clean);
            }
        }
        if (candidateExpressions.isEmpty()) {
            return CompiledExpressionPlan.empty(request);
        }

        var resolution = expressionResolver.resolve(
                request.connectionId(), request.schemaFingerprint(), candidateExpressions, request.measures(), request.measures()
        );

        List<String> missingCalcExprs = resolution.unresolved().stream()
                .filter(msg -> matchesAnyTerm(msg, requiredCalculations))
                .toList();

        if (!missingCalcExprs.isEmpty()) {
            if (requireAllCalculationExpressions) {
                throw new IllegalArgumentException("Unresolved calculation expressions: " + missingCalcExprs);
            }
            log.warn("Proceeding without AST expression definitions for calculation terms: {}", missingCalcExprs);
        }

        Map<String, ResolvedAnalyticalRequest.Binding> bindings = new LinkedHashMap<>();
        for (var binding : request.measures()) {
            bindings.put(binding.businessTerm(), binding);
        }
        Map<String, String> compiled = new LinkedHashMap<>();
        for (var entry : resolution.resolved().entrySet()) {
            try {
                compiled.put(entry.getKey(), expressionCompiler.compile(entry.getValue(), bindings, Map.of()));
            } catch (RuntimeException compileEx) {
                log.warn("Skipping uncompilable expression '{}': {}", entry.getKey(), compileEx.getMessage());
            }
        }
        return new CompiledExpressionPlan(request.connectionId(), snapshot.fingerprint(), compiled);
    }

    private AnalyticalRequirementExtractionService.Requirements extractRequirementsCached(
            ResolvedAnalyticalRequest request,
            List<String> catalog
    ) {
        String key = sha256(
                safeLower(request.connectionId()) + "|"
                        + safeLower(request.schemaFingerprint()) + "|"
                        + normalizeQuestion(request.originalQuestion())
        );
        long now = Instant.now().getEpochSecond();
        CachedRequirements cached = requirementsCache.get(key);
        if (cached != null && now < cached.expiresAtSec()) {
            return cached.req();
        }
        AnalyticalRequirementExtractionService.Requirements req;
        try {
            req = requirementExtractor.extract(request.originalQuestion(), catalog);
        } catch (RuntimeException ex) {
            log.warn("Requirement extraction failed during expression compilation; falling back to bound measures/calculations: {}",
                    ex.getMessage());
            req = AnalyticalRequirementExtractionService.Requirements.empty();
        }
        requirementsCache.put(key, new CachedRequirements(req, now + REQ_CACHE_TTL_SEC));
        return req;
    }

    private String dedupeFailureMessage(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String[] parts = raw.split("\\s*;\\s*");
        Set<String> unique = new LinkedHashSet<>();
        for (String p : parts) {
            String trimmed = p.trim();
            if (!trimmed.isEmpty()) unique.add(trimmed);
        }
        return String.join("; ", unique);
    }

    private String normalizeQuestion(String q) {
        return q == null ? "" : q.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private String safeLower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private boolean matchesAnyTerm(String diagnosticMsg, Set<String> terms) {
        if (diagnosticMsg == null || terms == null || terms.isEmpty()) {
            return false;
        }
        String lowerMsg = diagnosticMsg.trim().toLowerCase(Locale.ROOT);
        for (String term : terms) {
            String lowerTerm = term.trim().toLowerCase(Locale.ROOT);
            if (lowerTerm.isEmpty()) {
                continue;
            }
            if (lowerMsg.equals(lowerTerm)
                    || lowerMsg.startsWith(lowerTerm + " ")
                    || lowerMsg.startsWith(lowerTerm + "(")
                    || lowerMsg.startsWith(lowerTerm + ":")) {
                return true;
            }
        }
        return false;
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
        if (lower.contains("nested aggregate")) return "nested_aggregate";
        if (lower.contains("time bucketing")) return "time_bucketing";
        if (lower.contains("rank or dense_rank")) return "missing_rank_fn";
        if (lower.contains("fact-to-fact") || lower.contains("multiplication")) return "fact_multiplication";
        if (lower.contains("date-interval") || (lower.contains("operator does not exist") && lower.contains("interval"))) {
            return "date_interval_type_mismatch";
        }
        if (lower.contains("scalar subquery in comparison/between")) return "scalar_subquery_predicate";

        Set<String> targets = new LinkedHashSet<>();
        Matcher tblErr = TABLE_IN_COL_ERR_PATTERN.matcher(message);
        while (tblErr.find()) {
            targets.add(tblErr.group(3).toLowerCase(Locale.ROOT) + "." + tblErr.group(2).toLowerCase(Locale.ROOT));
        }
        Matcher joinErr = UNVERIFIED_JOIN_PATTERN.matcher(message);
        while (joinErr.find()) {
            targets.add("join:" + joinErr.group(1).replaceAll("\\s+", "").toLowerCase(Locale.ROOT));
        }
        if (!targets.isEmpty()) {
            return "schema_binding:" + String.join("|", targets);
        }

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
        String safeFailure = dedupeFailureMessage(currentFailure == null ? "" : currentFailure);
        String lower = safeFailure.toLowerCase(Locale.ROOT);

        Set<String> forbiddenCols = new LinkedHashSet<>();
        Matcher tblErrMatcher = TABLE_IN_COL_ERR_PATTERN.matcher(safeFailure);
        while (tblErrMatcher.find()) {
            String tbl = tblErrMatcher.group(3).toLowerCase(Locale.ROOT);
            String col = tblErrMatcher.group(2).toLowerCase(Locale.ROOT);
            forbiddenCols.add(tbl + "." + col);
        }
        Matcher badColMatcher = MISSING_COL_PATTERN.matcher(safeFailure);
        while (badColMatcher.find()) {
            String badRef = firstNonNullGroup(badColMatcher, 1, 2);
            if (badRef != null) {
                forbiddenCols.add(badRef.toLowerCase(Locale.ROOT));
            }
        }
        if (!forbiddenCols.isEmpty()) {
            sb.append("FORBIDDEN_COLUMNS: ").append(String.join(", ", forbiddenCols)).append(". ");
            if (snapshot != null && snapshot.tables() != null) {
                List<String> provenanceHints = new ArrayList<>();
                for (String badRef : forbiddenCols) {
                    String bareCol = badRef.contains(".") ? badRef.substring(badRef.lastIndexOf('.') + 1) : badRef;
                    List<String> owners = snapshot.tables().stream()
                            .filter(t -> t.name() != null && t.columns() != null && t.columns().stream()
                                    .anyMatch(c -> c.name() != null && c.name().equalsIgnoreCase(bareCol)))
                            .map(t -> t.name().toLowerCase(Locale.ROOT))
                            .distinct()
                            .toList();
                    if (!owners.isEmpty()) {
                        provenanceHints.add(bareCol + " only exists in [" + String.join(", ", owners) + "]");
                    }
                }
                if (!provenanceHints.isEmpty()) {
                    sb.append("COLUMN_PROVENANCE: ").append(String.join("; ", provenanceHints)).append(". ");
                    sb.append("SCHEMA_BINDING_REPAIR: Remove every forbidden table.column predicate; join one of the owning tables in COLUMN_PROVENANCE via ALLOWED_JOINS, or omit the predicate if no FK path exists. ");
                }
            }
        }

        Set<String> forbiddenJoins = new LinkedHashSet<>();
        Matcher joinErrMatcher = UNVERIFIED_JOIN_PATTERN.matcher(safeFailure);
        while (joinErrMatcher.find()) {
            forbiddenJoins.add(joinErrMatcher.group(1).trim());
        }
        if (!forbiddenJoins.isEmpty()) {
            sb.append("FORBIDDEN_JOIN_PREDICATES: ").append(String.join(" | ", forbiddenJoins)).append(". ");
        }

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
                    .append("'. Never borrow aliases from another CTE or sibling table; omit unreachable grouping keys from that CTE and join CTEs only on their shared projected aliases. ");
        }

        Matcher aliasMatcher = UNDECLARED_ALIAS_PATTERN.matcher(safeFailure);
        if (aliasMatcher.find()) {
            String badAlias = firstNonNullGroup(aliasMatcher, 1, 2);
            if (badAlias != null) {
                sb.append("FORBIDDEN_ALIAS: ").append(badAlias)
                        .append(" is not declared in FROM/JOIN. Use only declared CTE aliases in outer SELECT/JOIN/ORDER BY. ");
            }
        }

        Matcher hintMatcher = PG_HINT_PATTERN.matcher(safeFailure);
        if (hintMatcher.find()) {
            sb.append("DB_HINT: ").append(hintMatcher.group(1).trim()).append(". ");
        }

        Set<String> targetTables = new LinkedHashSet<>();
        Matcher tblErr = TABLE_IN_COL_ERR_PATTERN.matcher(safeFailure);
        while (tblErr.find()) {
            targetTables.add(tblErr.group(3).toLowerCase(Locale.ROOT));
        }
        Matcher tableHintMatcher = TABLE_HINT_PATTERN.matcher(safeFailure);
        while (tableHintMatcher.find()) {
            targetTables.add(tableHintMatcher.group(1).toLowerCase(Locale.ROOT));
        }

        if (lower.contains("nested aggregate")) {
            sb.append("MANDATORY FIX: Never nest aggregate functions (e.g. SUM(... SUM(...))); compute inner aggregates in a CTE first. ");
        }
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
            sb.append("MANDATORY FIX: Use ONLY exact ALLOWED_JOINS edges. Do not join fact tables directly; aggregate each fact CTE at its own valid grain and join CTEs on their shared dimension keys. ");
        }
        if (lower.contains("missing grouping concept")) {
            sb.append("MANDATORY FIX: Include every requested grouping concept (or its *_id / *_name column) in CTE GROUP BY and final SELECT. ");
        }
        if (lower.contains("does not exist") || lower.contains("planning failed") || lower.contains("unknown column")) {
            sb.append("MANDATORY FIX: Use ONLY exact table.column pairs from ALLOWED_COLUMNS. Never GROUP BY or SELECT a column on a table that lacks it; aggregate that source at its own valid grain. ");
            if (snapshot != null && snapshot.tables() != null) {
                String compactCols = snapshot.tables().stream()
                        .filter(t -> targetTables.isEmpty() || (t.name() != null && targetTables.contains(t.name().toLowerCase(Locale.ROOT))))
                        .limit(targetTables.isEmpty() ? 10 : targetTables.size())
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