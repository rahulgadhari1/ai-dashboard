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
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class AdaptiveSqlOrchestrator {

    private static final int MAX_ATTEMPTS = 2;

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

        long startNs = System.nanoTime();
        SchemaSnapshot snapshot = knowledge.current(connectionId);

        ResolvedAnalyticalRequest resolved = structuredIntent.enrich(
                semanticResolver.resolve(connectionId, question)
        );

        if (resolved.needsClarification()) {
            throw new IllegalArgumentException(resolved.clarificationQuestion());
        }

        conceptCoverage.check(resolved).requireComplete();

        String requirements = semanticPrompts.build(resolved);

        boolean allowTimeExamples = !resolved.timeRequirements().isEmpty()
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
                        + "dimensions={}, measures={}, calculations={}, examples={}, failureHints={}",
                connectionId,
                snapshot.fingerprint(),
                resolved.dimensions().size(),
                resolved.measures().size(),
                resolved.calculations().size(),
                examples.size(),
                uniqueHints.size()
        );

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (!knowledge.current(connectionId).fingerprint().equals(snapshot.fingerprint())) {
                throw new IllegalStateException("Schema changed during SQL generation");
            }

            log.info("Adaptive SQL generation attempt {}/{}", attempt, MAX_ATTEMPTS);

            // Omit stale few-shot examples on repair attempts so biased SQL does not anchor retries.
            List attemptExamples = attempt == 1 ? examples : List.of();

            String sql = generator.generateResolved(
                    question,
                    snapshot,
                    resolved,
                    requirements,
                    attemptExamples,
                    diagnostic
            );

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

            try {
                String validatedSql = validateAndPlanCandidate(connectionId, snapshot, question, resolved, normalizedSql, attempt);
                log.info("SQL validation and database planning passed in {} ms. attempt={}, sha256={}",
                        elapsedMs(startNs), attempt, candidateHash);

                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, validatedSql, "PLANNED", null, null);
                approveSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, validatedSql);
                return validatedSql;

            } catch (RuntimeException primaryEx) {
                if (isMissingRankFunctionError(primaryEx.getMessage())) {
                    String wrappedSql = wrapTopOrderLimitWithDenseRank(normalizedSql);
                    if (wrappedSql != null && !wrappedSql.equals(normalizedSql)) {
                        try {
                            log.info("Attempting deterministic DENSE_RANK CTE wrap for plain ranking validator. attempt={}", attempt);
                            analyticalAst.validate(resolved, wrappedSql);
                            String validatedWrapped = validateAndPlanCandidate(
                                    connectionId, snapshot, question, resolved, wrappedSql, attempt
                            );
                            log.info("Deterministic DENSE_RANK CTE wrap passed in {} ms. attempt={}",
                                    elapsedMs(startNs), attempt);

                            recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, validatedWrapped, "PLANNED", null, null);
                            approveSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, validatedWrapped);
                            return validatedWrapped;
                        } catch (RuntimeException wrapEx) {
                            log.warn("Deterministic DENSE_RANK CTE wrap failed validation/planning: {}", wrapEx.getMessage());
                        }
                    } else {
                        log.debug("Deterministic DENSE_RANK CTE wrap skipped (no matching ORDER BY ... LIMIT N shape). attempt={}", attempt);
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
                diagnostic = buildRepairDiagnostic(schemaLessons, currentFailure);

                log.warn("SQL validation failed. attempt={}, sha256={}, type={}, reason={} | sql={}",
                        attempt, candidateHash, primaryEx.getClass().getSimpleName(), primaryEx.getMessage(), normalizedSql);
                recordSafely(connectionId, snapshot.fingerprint(), snapshot.dialect(), question, normalizedSql, "FAILED", null, currentFailure);
            }
        }

        throw new IllegalStateException(
                "No valid SQL after attempts (elapsed=" + elapsedMs(startNs) + "ms). Last failure: " + lastFailure
        );
    }

    private boolean asksForTimeBreakdown(String question) {
        return question != null && EXPLICIT_TIME_REQUEST_PATTERN.matcher(question).find();
    }

    private String validateAndPlanCandidate(
            String connectionId,
            SchemaSnapshot snapshot,
            String question,
            ResolvedAnalyticalRequest resolved,
            String sql,
            int attempt
    ) {
        preValidateCandidate(sql);

        log.info("Running analytical AST validation. attempt={}", attempt);
        analyticalAst.validate(resolved, sql);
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

    /**
     * Generic rewrite: converts a trailing {@code ORDER BY <expr> LIMIT N} query into a
     * {@code DENSE_RANK() OVER (ORDER BY <expr>)} CTE filtered to {@code rnk <= N}.
     */
    private String wrapTopOrderLimitWithDenseRank(String sql) {
        if (sql == null || sql.isBlank()) {
            return null;
        }
        if (RANK_FN_PATTERN.matcher(sql).find() || SET_OP_PATTERN.matcher(sql).find()) {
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
            if (inSingleQuote || inDoubleQuote) {
                continue;
            }
            if (ch == '(') {
                topLevelDepth++;
            } else if (ch == ')') {
                topLevelDepth = Math.max(0, topLevelDepth - 1);
            } else if (topLevelDepth == 0 && regionMatchesWord(sql, i, "order") && hasNextWord(sql, i + 5, "by")) {
                lastOrderIdx = i;
            }
        }

        if (lastOrderIdx < 0) {
            return null;
        }

        String prefix = sql.substring(0, lastOrderIdx).stripTrailing();
        String tailCollapsed = sql.substring(lastOrderIdx).replaceAll("\\s+", " ").trim();

        Matcher matcher = TRAILING_ORDER_LIMIT_PATTERN.matcher(tailCollapsed);
        if (!matcher.matches()) {
            return null;
        }

        String orderClause = matcher.group(1).trim();
        String limitValue = matcher.group(2).trim();

        String upperPrefix = prefix.toUpperCase(Locale.ROOT);
        if (upperPrefix.startsWith("WITH ")) {
            int lastCteClose = findLastTopLevelCloseParen(prefix);
            if (lastCteClose < 0) {
                return null;
            }
            String cteHeader = prefix.substring(0, lastCteClose + 1);
            String outerSelect = prefix.substring(lastCteClose + 1).strip();
            if (!outerSelect.toUpperCase(Locale.ROOT).startsWith("SELECT ")) {
                return null;
            }
            return cteHeader
                    + ", ranked_base AS (\n"
                    + "    SELECT base_q.*, DENSE_RANK() OVER (ORDER BY " + orderClause + ") AS rnk\n"
                    + "    FROM (" + outerSelect + ") base_q\n"
                    + ")\n"
                    + "SELECT *\n"
                    + "FROM ranked_base\n"
                    + "WHERE rnk <= " + limitValue + "\n"
                    + "ORDER BY rnk";
        }

        return "WITH ranked_base AS (\n"
                + "    SELECT base_q.*, DENSE_RANK() OVER (ORDER BY " + orderClause + ") AS rnk\n"
                + "    FROM (" + prefix + ") base_q\n"
                + ")\n"
                + "SELECT *\n"
                + "FROM ranked_base\n"
                + "WHERE rnk <= " + limitValue + "\n"
                + "ORDER BY rnk";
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
        if (end > text.length()) return false;
        if (!text.regionMatches(true, index, word, 0, word.length())) return false;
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
        if (lower.contains("setoperationlist") && lower.contains("plainselect")) return "jsqlparser_union_cast";
        if (lower.contains("does not exist") || lower.contains("planning failed")) return "missing_or_out_of_scope_column";
        if (lower.contains("window functions are not allowed inside where")) return "window_in_where";
        return lower.replaceAll("\\s+", " ").trim();
    }

    private String buildRepairDiagnostic(String schemaLessons, String currentFailure) {
        StringBuilder sb = new StringBuilder();
        String lower = currentFailure == null ? "" : currentFailure.toLowerCase(Locale.ROOT);

        if (lower.contains("time bucketing")) {
            sb.append("MANDATORY FIX: Remove DATE_TRUNC, EXTRACT, date_part, strftime, to_char, and unrequested date/time GROUP BY columns; also remove tables not needed for VERIFIED DIMENSIONS or VERIFIED MEASURES. ");
        }
        if (lower.contains("rank or dense_rank") || lower.contains("ranking") || lower.contains("window functions are not allowed inside where")) {
            sb.append("MANDATORY FIX: Aggregate measures in one CTE, compute DENSE_RANK() or RANK() OVER (...) in a single ranking CTE projecting every rank alias, and filter rank <= N in the outer query. ");
        }
        if (lower.contains("does not exist") || lower.contains("planning failed")) {
            sb.append("MANDATORY FIX: Only reference column aliases explicitly selected in the immediately preceding CTE; define all DENSE_RANK()/RANK() aliases in the same CTE as the columns you filter or order by. ");
        }
        if (schemaLessons != null && !schemaLessons.isBlank()) {
            sb.append(schemaLessons);
        }
        if (currentFailure != null && !currentFailure.isBlank()) {
            if (!sb.isEmpty()) sb.append(" | ");
            sb.append("Latest error: ").append(currentFailure);
        }
        return sb.toString();
    }

    private String safeMessage(String msg) {
        return msg == null ? "" : msg.trim().toLowerCase(Locale.ROOT);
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