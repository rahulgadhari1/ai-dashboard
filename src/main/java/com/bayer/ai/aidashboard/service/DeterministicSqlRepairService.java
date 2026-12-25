package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.*;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Conservative AST-assisted correction of an unambiguous CTE/derived-table column owner.
 * It never guesses physical-table columns and never invents projections.
 * A correction is accepted only if parsing and all existing validators pass.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DeterministicSqlRepairService {
    private final SqlScopeValidator sqlScopeValidator;
    private final SqlMetadataValidator sqlMetadataValidator;
    private final SqlSafetyService sqlSafetyService;
    private final SqlAnalyticsSemanticValidator semanticValidator;

    private static final Pattern CTE_PROJ_ERROR = Pattern.compile(
            "(?i)^Column\\s+([A-Za-z_][A-Za-z_0-9]*)\\.([A-Za-z_][A-Za-z_0-9]*)\\s+is not projected by its CTE/derived table$");

    private static final Pattern QUALIFIED_UNKNOWN_ERROR = Pattern.compile(
            "(?i)(?:Unknown column reference|column)\\s+([A-Za-z_][A-Za-z_0-9]*)\\.([A-Za-z_][A-Za-z_0-9]*)(?:\\s+does not exist)?");

    /** Returns unchanged SQL when no provably safe repair is available. */
    public String repair(String sql, List<String> validationErrors, AnalyticalPlan plan) {
        Objects.requireNonNull(plan, "plan");
        if (sql == null || sql.isBlank() || validationErrors == null || validationErrors.isEmpty()) return sql;
        try {
            Statement parsed = CCJSqlParserUtil.parse(sql);
            if (!(parsed instanceof Select select)) return sql;
            List<QueryScope> scopes = new ArrayList<>();
            collect(select, Map.of(), scopes);
            String candidate = sql;
            boolean changed = false;
            for (String error : new LinkedHashSet<>(validationErrors)) {
                String trimmed = error == null ? "" : error.trim();
                Matcher m = CTE_PROJ_ERROR.matcher(trimmed);
                boolean fromUnknownRef = false;
                if (!m.matches()) {
                    m = QUALIFIED_UNKNOWN_ERROR.matcher(trimmed);
                    if (!m.find()) continue;
                    fromUnknownRef = true;
                }
                String badAlias = norm(m.group(1)), column = norm(m.group(2));
                // Never repair when the same alias is declared in multiple scopes.
                List<QueryScope> owners = scopes.stream()
                        .filter(s -> s.sources.containsKey(badAlias)).toList();
                if (owners.size() != 1) continue;
                QueryScope scope = owners.get(0);
                Set<String> badProjection = scope.sources.get(badAlias);
                if (fromUnknownRef && badProjection == null) continue; // physical table: never guess
                if (badProjection == null || badProjection.contains(column) || badProjection.contains("*")) continue;
                List<String> alternatives = scope.sources.entrySet().stream()
                        .filter(e -> !e.getKey().equals(badAlias))
                        .filter(e -> e.getValue() != null && e.getValue().contains(column))
                        .map(Map.Entry::getKey).toList();
                if (alternatives.size() != 1) continue;
                String replacementAlias = alternatives.get(0);
                // Require alias names to be globally unique across parsed query blocks.
                if (scopes.stream().filter(s -> s.sources.containsKey(replacementAlias)).count() != 1) continue;
                String next = replaceQualifiedReference(candidate, badAlias, column, replacementAlias);
                if (!next.equals(candidate)) {
                    candidate = next;
                    changed = true;
                    log.info("Deterministic CTE owner repair: {}.{} -> {}.{}",
                            badAlias, column, replacementAlias, column);
                }
            }
            if (!changed) return sql;
            candidate = sqlSafetyService.validateAndFix(candidate);
            ValidationResult scopeResult = sqlScopeValidator.validate(candidate);
            ValidationResult metadataResult = sqlMetadataValidator.validate(candidate);
            ValidationResult semanticResult = semanticValidator.validate(plan, candidate);
            if (!scopeResult.isValid() || !metadataResult.isValid() || !semanticResult.isValid()) {
                log.info("Deterministic candidate rejected (scope={}, metadata={}, semantic={}); deferring to LLM repair",
                        scopeResult.isValid(), metadataResult.isValid(), semanticResult.isValid());
                return sql;
            }
            return candidate;
        } catch (Exception ex) {
            log.debug("Deterministic repair skipped: {}", ex.getMessage());
            return sql;
        }
    }

    private void collect(Select select, Map<String, Set<String>> inherited, List<QueryScope> scopes) {
        Map<String, Set<String>> ctes = new LinkedHashMap<>(inherited);
        if (select.getWithItemsList() != null) {
            for (WithItem item : select.getWithItemsList()) {
                if (item.getSelect() != null) collect(item.getSelect(), ctes, scopes);
                if (item.getAlias() != null && item.getSelect() != null)
                    ctes.put(norm(item.getAlias().getName()), projections(item.getSelect()));
            }
        }
        PlainSelect plain = select.getPlainSelect();
        if (plain == null) return;
        QueryScope scope = new QueryScope();
        register(plain.getFromItem(), ctes, scope, scopes);
        if (plain.getJoins() != null)
            for (Join join : plain.getJoins()) register(join.getRightItem(), ctes, scope, scopes);
        scopes.add(scope);
    }

    private void register(FromItem from, Map<String, Set<String>> ctes,
                          QueryScope scope, List<QueryScope> scopes) {
        if (from instanceof Table table) {
            String name = norm(table.getName());
            String alias = table.getAlias() == null ? name : norm(table.getAlias().getName());
            scope.sources.put(alias, ctes.get(name)); // null = physical table
        } else if (from instanceof ParenthesedSelect derived) {
            if (derived.getSelect() != null) collect(derived.getSelect(), ctes, scopes);
            if (derived.getAlias() != null && derived.getSelect() != null)
                scope.sources.put(norm(derived.getAlias().getName()), projections(derived.getSelect()));
        }
    }

    private Set<String> projections(Select select) {
        Set<String> result = new LinkedHashSet<>();
        PlainSelect plain = select.getPlainSelect();
        if (plain == null || plain.getSelectItems() == null) return result;
        for (SelectItem<?> item : plain.getSelectItems()) {
            if (item.getAlias() != null) result.add(norm(item.getAlias().getName()));
            else if (item.getExpression() instanceof net.sf.jsqlparser.schema.Column c)
                result.add(norm(c.getColumnName()));
            else if ("*".equals(String.valueOf(item.getExpression()))) result.add("*");
        }
        return result;
    }

    /** Token-aware replacement: quoted literals and SQL comments are not modified. */
    private String replaceQualifiedReference(String sql, String alias, String column, String replacement) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        while (i < sql.length()) {
            char ch = sql.charAt(i);
            if (ch == '\'' || ch == '"') {
                char quote = ch; out.append(ch); i++;
                while (i < sql.length()) {
                    char c = sql.charAt(i++); out.append(c);
                    if (c == quote) {
                        if (i < sql.length() && sql.charAt(i) == quote) out.append(sql.charAt(i++));
                        else break;
                    }
                }
                continue;
            }
            if (ch == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                int end = sql.indexOf('\n', i);
                if (end < 0) end = sql.length();
                out.append(sql, i, end); i = end; continue;
            }
            if (ch == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                end = end < 0 ? sql.length() : end + 2;
                out.append(sql, i, end); i = end; continue;
            }
            if (Character.isLetter(ch) || ch == '_') {
                int start = i++;
                while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) i++;
                String token = sql.substring(start, i);
                int dot = i;
                while (dot < sql.length() && Character.isWhitespace(sql.charAt(dot))) dot++;
                if (token.equalsIgnoreCase(alias) && dot < sql.length() && sql.charAt(dot) == '.') {
                    int colStart = dot + 1;
                    while (colStart < sql.length() && Character.isWhitespace(sql.charAt(colStart))) colStart++;
                    int colEnd = colStart;
                    while (colEnd < sql.length() && (Character.isLetterOrDigit(sql.charAt(colEnd)) || sql.charAt(colEnd) == '_')) colEnd++;
                    if (sql.substring(colStart, colEnd).equalsIgnoreCase(column)) {
                        out.append(replacement).append(sql, i, colEnd);
                        i = colEnd; continue;
                    }
                }
                out.append(token); continue;
            }
            out.append(ch); i++;
        }
        return out.toString();
    }

    private String norm(String text) { return text.toLowerCase(Locale.ROOT); }
    private static final class QueryScope {
        private final Map<String, Set<String>> sources = new LinkedHashMap<>();
    }
}