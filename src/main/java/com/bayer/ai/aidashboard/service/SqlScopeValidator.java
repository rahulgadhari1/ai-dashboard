package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.SchemaKnowledgeService;
import com.bayer.ai.aidashboard.adaptive.SchemaSnapshot;
import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.util.deparser.ExpressionDeParser;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class SqlScopeValidator {

    private final SchemaKnowledgeService knowledge;

    public ValidationResult validate(String sql) {
        return validateInternal(sql, null);
    }

    public ValidationResult validate(String connectionId, String sql) {
        return validateInternal(sql, knowledge.current(connectionId));
    }

    private ValidationResult validateInternal(String sql, SchemaSnapshot snapshot) {
        List<String> errors = new ArrayList<>();
        try {
            if (!(CCJSqlParserUtil.parse(sql) instanceof Select s)) {
                return ValidationResult.failure("SELECT required");
            }
            inspect(s, new LinkedHashMap<>(), null, snapshot, errors);
        } catch (Exception ex) {
            errors.add("Scope parsing failed: " + ex.getMessage());
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(errors));
        return unique.isEmpty() ? ValidationResult.success() : ValidationResult.failure(unique);
    }

    private void inspect(
            Select s,
            Map<String, Set<String>> inherited,
            Scope parent,
            SchemaSnapshot snapshot,
            List<String> errors
    ) {
        if (s == null) {
            return;
        }
        Map<String, Set<String>> ctes = new LinkedHashMap<>(inherited);
        if (s.getWithItemsList() != null) {
            for (WithItem w : s.getWithItemsList()) {
                if (w.getSelect() != null) {
                    inspect(w.getSelect(), ctes, null, snapshot, errors);
                    if (w.getAlias() != null) {
                        ctes.put(norm(w.getAlias().getName()), projection(w.getSelect()));
                    }
                }
            }
        }

        if (s instanceof ParenthesedSelect ps) {
            inspect(ps.getSelect(), ctes, parent, snapshot, errors);
            return;
        }

        if (s instanceof SetOperationList setOp) {
            if (setOp.getSelects() != null) {
                for (Select branch : setOp.getSelects()) {
                    inspect(branch, ctes, parent, snapshot, errors);
                }
            }
            if (setOp.getOrderByElements() != null && setOp.getSelects() != null && !setOp.getSelects().isEmpty()) {
                Scope unionScope = new Scope(parent);
                Set<String> firstCols = projection(setOp.getSelects().get(0));
                if (!firstCols.isEmpty()) {
                    unionScope.sources.put("__union__", firstCols);
                }
                for (OrderByElement o : setOp.getOrderByElements()) {
                    check(o.getExpression(), unionScope, ctes, snapshot, errors);
                }
            }
            return;
        }

        if (!(s instanceof PlainSelect p)) {
            return;
        }

        Scope scope = new Scope(parent);
        register(p.getFromItem(), ctes, scope, snapshot, errors);
        if (p.getJoins() != null) {
            for (Join j : p.getJoins()) {
                register(j.getRightItem(), ctes, scope, snapshot, errors);
            }
        }
        if (p.getSelectItems() != null) {
            for (SelectItem<?> i : p.getSelectItems()) {
                check(i.getExpression(), scope, ctes, snapshot, errors);
            }
        }
        check(p.getWhere(), scope, ctes, snapshot, errors);
        check(p.getHaving(), scope, ctes, snapshot, errors);
        if (p.getGroupBy() != null && p.getGroupBy().getGroupByExpressionList() != null) {
            for (Object e : p.getGroupBy().getGroupByExpressionList().getExpressions()) {
                if (e instanceof Expression expr) {
                    check(expr, scope, ctes, snapshot, errors);
                }
            }
        }
        if (p.getJoins() != null) {
            for (Join j : p.getJoins()) {
                if (j.getOnExpressions() != null) {
                    for (Expression e : j.getOnExpressions()) {
                        check(e, scope, ctes, snapshot, errors);
                    }
                }
            }
        }
        if (p.getOrderByElements() != null) {
            for (OrderByElement o : p.getOrderByElements()) {
                check(o.getExpression(), scope, ctes, snapshot, errors);
            }
        }
    }

    private void register(
            FromItem f,
            Map<String, Set<String>> ctes,
            Scope scope,
            SchemaSnapshot snapshot,
            List<String> errors
    ) {
        if (f instanceof Table t) {
            String name = norm(t.getName());
            String alias = t.getAlias() == null ? name : norm(t.getAlias().getName());
            Set<String> cols = ctes.get(name);
            if (cols == null && snapshot != null) {
                List<SchemaSnapshot.TableInfo> matches = snapshot.tables().stream()
                        .filter(x -> norm(x.name()).equals(name)
                                && (t.getSchemaName() == null || norm(x.schema()).equals(norm(t.getSchemaName()))))
                        .toList();
                if (matches.size() == 1) {
                    cols = new HashSet<>();
                    for (var c : matches.get(0).columns()) {
                        cols.add(norm(c.name()));
                    }
                } else if (matches.size() > 1) {
                    errors.add("Ambiguous unqualified physical table: " + name);
                } else {
                    errors.add("Unknown physical table: " + name);
                }
            }
            scope.sources.put(alias, cols);
        } else if (f instanceof ParenthesedSelect n) {
            if (n.getSelect() != null) {
                inspect(n.getSelect(), ctes, scope.parent, snapshot, errors);
            }
            if (n.getAlias() == null) {
                errors.add("Derived table requires alias");
            } else {
                scope.sources.put(
                        norm(n.getAlias().getName()),
                        n.getSelect() == null ? Set.of() : projection(n.getSelect())
                );
            }
        }
    }

    private void check(
            Expression e,
            Scope scope,
            Map<String, Set<String>> ctes,
            SchemaSnapshot snapshot,
            List<String> errors
    ) {
        if (e == null) {
            return;
        }
        ExpressionDeParser visitor = new ExpressionDeParser() {
            @Override
            public void visit(Column c) {
                Table t = c.getTable();
                if (t == null || t.getName() == null || t.getName().isBlank()) {
                    return;
                }
                String alias = norm(t.getName());
                String column = norm(c.getColumnName());
                for (Scope current = scope; current != null; current = current.parent) {
                    if (current.sources.containsKey(alias)) {
                        Set<String> cols = current.sources.get(alias);
                        if (cols != null && !cols.contains("*") && !cols.contains(column)) {
                            errors.add("Column " + alias + "." + column + " is not visible from its source");
                        }
                        return;
                    }
                }
                errors.add("Alias " + alias + " is not visible in this query scope");
            }

            @Override
            public void visit(Select nested) {
                inspect(nested, ctes, scope, snapshot, errors);
            }
        };
        visitor.setBuffer(new StringBuilder());
        e.accept(visitor);
    }

    private Set<String> projection(Select s) {
        Set<String> out = new LinkedHashSet<>();
        if (s == null) {
            return out;
        }
        if (s instanceof ParenthesedSelect ps) {
            return projection(ps.getSelect());
        }
        if (s instanceof SetOperationList setOp && setOp.getSelects() != null && !setOp.getSelects().isEmpty()) {
            return projection(setOp.getSelects().get(0));
        }
        if (!(s instanceof PlainSelect p) || p.getSelectItems() == null) {
            return out;
        }
        for (SelectItem<?> item : p.getSelectItems()) {
            if (item.getAlias() != null) {
                out.add(norm(item.getAlias().getName()));
            } else if (item.getExpression() instanceof Column c) {
                out.add(norm(c.getColumnName()));
            } else if ("*".equals(String.valueOf(item.getExpression()))) {
                out.add("*");
            }
        }
        return out;
    }

    private String norm(String s) {
        return s == null ? "" : s.replace("\"", "").toLowerCase(Locale.ROOT);
    }

    private static final class Scope {
        final Scope parent;
        final Map<String, Set<String>> sources = new LinkedHashMap<>();

        Scope(Scope parent) {
            this.parent = parent;
        }
    }
}