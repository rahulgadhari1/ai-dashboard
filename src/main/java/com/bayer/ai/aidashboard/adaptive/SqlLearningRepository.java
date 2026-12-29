package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;
import java.util.regex.Pattern;

@Repository
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class SqlLearningRepository {

    private static final Pattern QUOTED_LITERAL = Pattern.compile("'[^']*'|\"[^\"]*\"");
    private static final Pattern NUMBER_TOKEN = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\b");
    private static final Pattern NON_WORD = Pattern.compile("[^a-z0-9_]+");

    private final JdbcTemplate store;

    public SqlLearningRepository(@Qualifier("learningJdbcTemplate") JdbcTemplate store) {
        this.store = store;
    }

    public void record(
            String connectionId,
            String fingerprint,
            String dialect,
            String question,
            String sql,
            String status,
            String errorCode,
            String errorMessage
    ) {
        String pattern = canonicalizePattern(question);
        store.update(
                "INSERT INTO ai_sql_learning_event " +
                        "(connection_id, schema_fingerprint, dialect, question_pattern, candidate_sql, outcome, error_code, error_message) " +
                        "VALUES (?,?,?,?,?,?,?,?)",
                connectionId,
                fingerprint,
                dialect,
                pattern,
                sql,
                status,
                errorCode,
                errorMessage
        );
    }

    public void markApproved(
            String connectionId,
            String fingerprint,
            String dialect,
            String question,
            String sql
    ) {
        String pattern = canonicalizePattern(question);
        int updated = store.update(
                "UPDATE ai_sql_learning_event SET outcome = 'APPROVED' " +
                        "WHERE id = (" +
                        "  SELECT id FROM ai_sql_learning_event " +
                        "  WHERE connection_id = ? AND schema_fingerprint = ? AND dialect = ? " +
                        "    AND (question_pattern = ? OR question_pattern = ?) AND candidate_sql = ? " +
                        "  ORDER BY id DESC LIMIT 1" +
                        ")",
                connectionId,
                fingerprint,
                dialect,
                pattern,
                question,
                sql
        );
        if (updated == 0) {
            record(connectionId, fingerprint, dialect, question, sql, "APPROVED", null, null);
        }
        log.debug("Marked SQL as APPROVED for connection={}, fingerprint={}, pattern='{}'",
                connectionId, fingerprint, pattern);
    }

    public List verifiedExamples(
            String connectionId,
            String fingerprint,
            String dialect,
            int limit
    ) {
        return verifiedExamplesForQuestion(connectionId, fingerprint, dialect, null, limit);
    }

    public List<String> verifiedExamplesForQuestion(
            String connectionId,
            String fingerprint,
            String dialect,
            String question,
            int limit
    ) {
        int safeLimit = Math.max(0, Math.min(limit, 5));
        if (safeLimit == 0) {
            return Collections.emptyList();
        }

        List rows = store.queryForList(
                "SELECT question_pattern, candidate_sql FROM ai_sql_learning_event " +
                        "WHERE connection_id = ? AND schema_fingerprint = ? AND dialect = ? " +
                        "  AND outcome IN ('APPROVED', 'PLANNED') " +
                        "ORDER BY CASE WHEN outcome = 'APPROVED' THEN 0 ELSE 1 END, id DESC LIMIT 100",
                connectionId,
                fingerprint,
                dialect
        );

        String targetPattern = canonicalizePattern(question);
        Set<String> queryTokens = tokenize(targetPattern);
        String targetShape = inferAnalyticalShape(targetPattern);
        boolean queryHasFilter = targetPattern.contains("filter") || targetPattern.contains("drill");

        List<ScoredCandidate> scored = new ArrayList<>();
        Set<String> seenSql = new LinkedHashSet<>();

        for (Object item : rows) {
            if (!(item instanceof Map row)) {
                continue;
            }
            String sql = row.get("candidate_sql") == null ? "" : String.valueOf(row.get("candidate_sql")).trim();
            if (sql.isEmpty() || !seenSql.add(sql.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String rawPattern = row.get("question_pattern") == null ? "" : String.valueOf(row.get("question_pattern"));
            String normPattern = canonicalizePattern(rawPattern);
            int overlap = tokenOverlap(queryTokens, tokenize(normPattern));
            int shapeBonus = (!targetShape.isEmpty() && targetShape.equals(inferAnalyticalShape(normPattern))) ? 2 : 0;
            int cteBonus = sql.toLowerCase(Locale.ROOT).contains("with ") ? 1 : 0;
            boolean exampleHasFilter = normPattern.contains("filter") || normPattern.contains("drill");
            int filterAlignment = (queryHasFilter == exampleHasFilter) ? 1 : -2;

            scored.add(new ScoredCandidate(
                    overlap * 3 + shapeBonus + cteBonus + filterAlignment,
                    sql,
                    inferSqlSignature(sql)
            ));
        }

        scored.sort((a, b) -> Integer.compare(b.score, a.score));

        // Select top examples while encouraging distinct SQL query shapes across different prompts
        List<String> result = new ArrayList<>();
        Set<String> usedSignatures = new LinkedHashSet<>();
        for (ScoredCandidate cand : scored) {
            if (result.size() >= safeLimit) {
                break;
            }
            if (usedSignatures.add(cand.signature) || scored.size() <= safeLimit) {
                result.add(cand.sql);
            }
        }
        for (ScoredCandidate cand : scored) {
            if (result.size() >= safeLimit) {
                break;
            }
            if (!result.contains(cand.sql)) {
                result.add(cand.sql);
            }
        }
        return result;
    }

    public List recentFailureHints(
            String connectionId,
            String fingerprint,
            String dialect,
            int limit
    ) {
        int safeLimit = Math.max(0, Math.min(limit, 5));
        if (safeLimit == 0) {
            return Collections.emptyList();
        }

        List rows = store.queryForList(
                "SELECT error_message FROM ai_sql_learning_event " +
                        "WHERE connection_id = ? AND schema_fingerprint = ? AND dialect = ? " +
                        "  AND outcome = 'FAILED' AND error_message IS NOT NULL AND error_message <> '' " +
                        "ORDER BY id DESC LIMIT 30",
                connectionId,
                fingerprint,
                dialect
        );

        List<String> hints = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object item : rows) {
            if (!(item instanceof Map row)) {
                continue;
            }
            String msg = row.get("error_message") == null ? "" : String.valueOf(row.get("error_message")).trim();
            String canonicalMsg = normalizeFailureMessage(msg);
            if (!canonicalMsg.isEmpty() && seen.add(canonicalMsg)) {
                hints.add(canonicalMsg);
                if (hints.size() >= safeLimit) {
                    break;
                }
            }
        }
        return hints;
    }

    public void markExecutedApproved(String question, String sql) {
        if (sql == null || sql.isBlank()) {
            return;
        }
        String pattern = canonicalizePattern(question);
        int updated = store.update(
                "UPDATE ai_sql_learning_event SET outcome = 'APPROVED' " +
                        "WHERE id = (" +
                        "  SELECT id FROM ai_sql_learning_event " +
                        "  WHERE candidate_sql = ? AND (question_pattern = ? OR ? = '') " +
                        "  ORDER BY id DESC LIMIT 1" +
                        ")",
                sql,
                pattern,
                pattern
        );
        if (updated == 0) {
            store.update(
                    "INSERT INTO ai_sql_learning_event " +
                            "(connection_id, schema_fingerprint, dialect, question_pattern, candidate_sql, outcome) " +
                            "VALUES ('default', " +
                            "  COALESCE((SELECT schema_fingerprint FROM ai_sql_learning_event WHERE connection_id='default' ORDER BY id DESC LIMIT 1), ''), " +
                            "  COALESCE((SELECT dialect FROM ai_sql_learning_event WHERE connection_id='default' ORDER BY id DESC LIMIT 1), 'PostgreSQL'), " +
                            "  ?, ?, 'APPROVED')",
                    pattern,
                    sql
            );
            log.debug("Inserted new APPROVED learning row from executed SQL for pattern='{}'", pattern);
        }
    }

    String canonicalizePattern(String question) {
        if (question == null || question.isBlank()) {
            return "";
        }
        String lower = question.toLowerCase(Locale.ROOT);
        lower = QUOTED_LITERAL.matcher(lower).replaceAll(" <val> ");
        lower = NUMBER_TOKEN.matcher(lower).replaceAll(" <num> ");
        String[] rawTokens = NON_WORD.split(lower);
        List<String> normalizedTokens = new ArrayList<>();
        for (String tok : rawTokens) {
            if (tok.isBlank()) {
                continue;
            }
            normalizedTokens.add(singularize(tok));
        }
        return String.join(" ", normalizedTokens).trim();
    }

    private String inferAnalyticalShape(String canonicalPattern) {
        if (canonicalPattern.isEmpty()) {
            return "";
        }
        boolean hasContribution = canonicalPattern.contains("contribution")
                || canonicalPattern.contains("share")
                || canonicalPattern.contains("percentage")
                || canonicalPattern.contains("percent");
        boolean hasTrend = canonicalPattern.contains("trend")
                || canonicalPattern.contains("monthly")
                || canonicalPattern.contains("quarterly")
                || canonicalPattern.contains("yearly")
                || canonicalPattern.contains("weekly")
                || canonicalPattern.contains("daily");
        boolean hasCompare = canonicalPattern.contains("compare")
                || canonicalPattern.contains("comparison")
                || canonicalPattern.contains("versus")
                || canonicalPattern.contains("vs");
        if (hasContribution) return "CONTRIBUTION";
        if (hasCompare) return "COMPARISON";
        if (hasTrend) return "TREND";
        return "GENERAL";
    }

    private String inferSqlSignature(String sql) {
        String lower = sql.toLowerCase(Locale.ROOT);
        boolean hasCte = lower.contains("with ");
        boolean hasWindow = lower.contains(" over (") || lower.contains(" over(");
        boolean hasJoin = lower.contains(" join ");
        return (hasCte ? "CTE+" : "") + (hasWindow ? "WIN+" : "") + (hasJoin ? "JOIN" : "FLAT");
    }

    private String normalizeFailureMessage(String msg) {
        if (msg == null || msg.isBlank()) {
            return "";
        }
        // Strip long SQL dumps after " | sql=" so recurring structural lessons deduplicate cleanly
        int pipeIdx = msg.indexOf(" | sql=");
        String head = pipeIdx > 0 ? msg.substring(0, pipeIdx).trim() : msg.trim();
        return head.replaceAll("\\s+", " ");
    }

    private String singularize(String word) {
        if (word.endsWith("ies") && word.length() > 4) {
            return word.substring(0, word.length() - 3) + "y";
        }
        if (word.endsWith("s") && !word.endsWith("ss") && word.length() > 3) {
            return word.substring(0, word.length() - 1);
        }
        return word;
    }

    private Set<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return Collections.emptySet();
        }
        String[] parts = NON_WORD.split(text.toLowerCase(Locale.ROOT));
        Set<String> tokens = new LinkedHashSet<>();
        for (String p : parts) {
            if (p.length() >= 3) {
                tokens.add(singularize(p));
            }
        }
        return tokens;
    }

    private int tokenOverlap(Set a, Set b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (Object t : a) {
            if (b.contains(t)) {
                count++;
            }
        }
        return count;
    }

    private record ScoredCandidate(int score, String sql, String signature) {}
}