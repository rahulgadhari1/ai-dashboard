package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.*;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class SqlAnalyticsSemanticValidator {

    private static final Pattern RANK_FN_PATTERN = Pattern.compile("\\b(?:DENSE_RANK|RANK)\\s*\\(");
    private static final Pattern NTILE_FN_PATTERN = Pattern.compile("\\bNTILE\\s*\\(");
    private static final Pattern CASE_WHEN_PATTERN = Pattern.compile("\\bCASE\\s+WHEN\\b", Pattern.DOTALL);
    private static final Pattern OVER_PATTERN = Pattern.compile("(?i)\\bOVER\\s*\\(");
    private static final Pattern RANK_ORDER_EXPR_PATTERN = Pattern.compile(
            "(?i)\\b(?:DENSE_RANK|RANK|NTILE)\\s*\\([^)]*\\)\\s*OVER\\s*\\([^)]*ORDER BY\\s+([A-Za-z_][A-Za-z_0-9.]*)"
    );

    private final AnalyticalPlanningService planningService;

    public ValidationResult validate(String connectionId, AnalyticalPlan plan, String sql) {
        return validate(plan, sql);
    }

    public ValidationResult validate(String question, String sql) {
        return validate(planningService.plan(question), sql);
    }

    public ValidationResult validate(AnalyticalPlan plan, String sql) {
        List<String> errors = new ArrayList<>();
        if (sql == null || sql.isBlank()) {
            return ValidationResult.failure("SQL is empty");
        }
        if (plan.needsClarification()) {
            return ValidationResult.failure("Analytical plan requires clarification: " + plan.clarificationQuestion());
        }

        try {
            Statement stmt = CCJSqlParserUtil.parse(sql);
            if (!(stmt instanceof Select select)) {
                return ValidationResult.failure("SELECT required");
            }

            String text = select.toString().toUpperCase(Locale.ROOT);

            if (plan.plainRanking()) {
                if (NTILE_FN_PATTERN.matcher(text).find()) {
                    errors.add("Unrequested NTILE buckets in plain ranking");
                }
                if (!RANK_FN_PATTERN.matcher(text).find()) {
                    errors.add("Plain ranking requires RANK or DENSE_RANK");
                }
            }

            for (var bucket : plan.buckets()) {
                Pattern bucketPattern = Pattern.compile("\\bNTILE\\s*\\(\\s*" + bucket.count() + "\\s*\\)");
                if (!bucketPattern.matcher(text).find()) {
                    errors.add("Missing NTILE(" + bucket.count() + ")");
                }
            }

            if (plan.partitioned() && plan.ranking() && !text.contains("PARTITION BY")) {
                errors.add("Grouped ranking requires PARTITION BY");
            }

            if (plan.flagAll()) {
                if (!CASE_WHEN_PATTERN.matcher(text).find()) {
                    errors.add("Flagging requires CASE WHEN");
                }
                PlainSelect main = extractPrimaryPlainSelect(select);
                if (main != null && main.getWhere() != null) {
                    errors.add("Flag-all query must not filter outer result");
                }
            }

            inspectSelect(select, errors);

            if (plan.ranking() && !plan.rankings().isEmpty()) {
                Set<String> allowed = new HashSet<>();
                for (var r : plan.rankings()) {
                    String measure = r.measure();
                    if (measure != null && !measure.isBlank()) {
                        allowed.add(stripQualifier(measure).toUpperCase(Locale.ROOT));
                    }
                }

                Matcher m = RANK_ORDER_EXPR_PATTERN.matcher(text);
                while (m.find()) {
                    String col = stripQualifier(m.group(1)).toUpperCase(Locale.ROOT);
                    if (isAggregateKeyword(col) || col.startsWith("TOTAL_")) {
                        continue;
                    }
                    if (!allowed.isEmpty() && !allowed.contains(col)) {
                        errors.add("Ranking order measure not authorized by analytical plan: " + col);
                    }
                }
            }
        } catch (Exception e) {
            errors.add("SQL semantic parsing failed: " + e.getMessage());
        }

        return errors.isEmpty()
                ? ValidationResult.success()
                : ValidationResult.failure(new ArrayList<>(new LinkedHashSet<>(errors)));
    }

    private void inspectSelect(Select select, List<String> errors) {
        if (select == null) {
            return;
        }
        if (select.getWithItemsList() != null) {
            for (WithItem w : select.getWithItemsList()) {
                if (w.getSelect() != null) {
                    inspectSelect(w.getSelect(), errors);
                }
            }
        }
        if (select instanceof ParenthesedSelect ps) {
            inspectSelect(ps.getSelect(), errors);
        } else if (select instanceof PlainSelect ps) {
            inspectPlainSelect(ps, errors);
        } else if (select instanceof SetOperationList setOp && setOp.getSelects() != null) {
            for (Select branch : setOp.getSelects()) {
                inspectSelect(branch, errors);
            }
        }
    }

    private void inspectPlainSelect(PlainSelect p, List<String> errors) {
        checkClause(p.getWhere(), "WHERE", errors);
        checkClause(p.getHaving(), "HAVING", errors);
        if (p.getJoins() != null) {
            for (Join j : p.getJoins()) {
                if (j.getOnExpressions() != null) {
                    for (Expression e : j.getOnExpressions()) {
                        checkClause(e, "JOIN ON", errors);
                    }
                }
            }
        }
    }

    private void checkClause(Expression expr, String clause, List<String> errors) {
        if (expr != null && OVER_PATTERN.matcher(expr.toString()).find()) {
            errors.add("Window function not allowed in " + clause);
        }
    }

    private PlainSelect extractPrimaryPlainSelect(Select select) {
        if (select == null) {
            return null;
        }
        if (select instanceof PlainSelect ps) {
            return ps;
        }
        if (select instanceof ParenthesedSelect ps) {
            return extractPrimaryPlainSelect(ps.getSelect());
        }
        if (select instanceof SetOperationList setOp && setOp.getSelects() != null) {
            for (Select branch : setOp.getSelects()) {
                PlainSelect ps = extractPrimaryPlainSelect(branch);
                if (ps != null) {
                    return ps;
                }
            }
        }
        return null;
    }

    private String stripQualifier(String identifier) {
        int idx = identifier.lastIndexOf('.');
        return idx >= 0 ? identifier.substring(idx + 1) : identifier;
    }

    private boolean isAggregateKeyword(String token) {
        return switch (token) {
            case "SUM", "COUNT", "AVG", "MIN", "MAX" -> true;
            default -> false;
        };
    }
}