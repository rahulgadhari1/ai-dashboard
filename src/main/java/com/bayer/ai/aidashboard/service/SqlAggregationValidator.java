package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.ValidationResult;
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
 * Conservative aggregation-grain guard. Rejects aggregate measures from
 * multiple distinct raw physical source aliases in one grouped SELECT.
 * Supports CTEs, derived tables, and set operations (UNION / UNION ALL / INTERSECT / EXCEPT).
 */
@Service
@Slf4j
public class SqlAggregationValidator {

    private static final Pattern AGG = Pattern.compile(
            "(?i)\\b(SUM|AVG|COUNT|MIN|MAX)\\s*\\(\\s*(?:DISTINCT\\s+)?([A-Za-z_][A-Za-z_0-9]*)\\."
    );

    public ValidationResult validate(String connectionId, String sql) {
        return validate(sql);
    }

    public ValidationResult validate(String sql) {
        if (sql == null || sql.isBlank()) {
            return ValidationResult.failure("Aggregation validation requires non-empty SQL");
        }
        List<String> errors = new ArrayList<>();
        try {
            Statement parsed = CCJSqlParserUtil.parse(sql);
            if (!(parsed instanceof Select select)) {
                return ValidationResult.failure("Aggregation validation requires SELECT SQL");
            }
            inspect(select, Set.of(), errors);
        } catch (Exception ex) {
            return ValidationResult.failure("Aggregation parsing failed: " + ex.getMessage());
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(errors));
        return unique.isEmpty() ? ValidationResult.success() : ValidationResult.failure(unique);
    }

    private void inspect(Select select, Set<String> inheritedCtes, List<String> errors) {
        if (select == null) {
            return;
        }
        Set<String> ctes = new HashSet<>(inheritedCtes);
        if (select.getWithItemsList() != null) {
            for (WithItem item : select.getWithItemsList()) {
                if (item.getSelect() != null) {
                    inspect(item.getSelect(), ctes, errors);
                }
                if (item.getAlias() != null && item.getAlias().getName() != null) {
                    ctes.add(norm(item.getAlias().getName()));
                }
            }
        }

        if (select instanceof ParenthesedSelect ps) {
            inspect(ps.getSelect(), ctes, errors);
            return;
        }

        if (select instanceof SetOperationList setOp) {
            if (setOp.getSelects() != null) {
                for (Select branch : setOp.getSelects()) {
                    inspect(branch, ctes, errors);
                }
            }
            return;
        }

        if (!(select instanceof PlainSelect plain)) {
            return;
        }

        Map<String, String> sources = new HashMap<>();
        register(plain.getFromItem(), ctes, sources, errors);
        if (plain.getJoins() != null) {
            for (Join join : plain.getJoins()) {
                register(join.getRightItem(), ctes, sources, errors);
            }
        }

        if (plain.getGroupBy() == null || plain.getSelectItems() == null) {
            return;
        }

        Set<String> owners = new LinkedHashSet<>();
        for (SelectItem<?> item : plain.getSelectItems()) {
            if (item.getExpression() == null) {
                continue;
            }
            Matcher matcher = AGG.matcher(item.getExpression().toString());
            while (matcher.find()) {
                String alias = norm(matcher.group(2));
                if ("PHYSICAL".equals(sources.get(alias))) {
                    owners.add(alias);
                }
            }
        }
        if (owners.size() > 1) {
            errors.add("Potential fact-to-fact aggregation multiplication across raw source aliases "
                    + owners + ". Aggregate each independent fact source at the output grain "
                    + "in separate CTEs before joining the results.");
        }
    }

    private void register(
            FromItem from,
            Set<String> ctes,
            Map<String, String> sources,
            List<String> errors
    ) {
        if (from == null) {
            return;
        }
        if (from instanceof Table table) {
            String name = norm(table.getName());
            if (name.isBlank()) {
                return;
            }
            String alias = table.getAlias() == null || table.getAlias().getName() == null
                    ? name
                    : norm(table.getAlias().getName());
            sources.put(alias, ctes.contains(name) ? "LOGICAL" : "PHYSICAL");
        } else if (from instanceof ParenthesedSelect nested && nested.getSelect() != null) {
            inspect(nested.getSelect(), ctes, errors);
            if (nested.getAlias() != null && nested.getAlias().getName() != null) {
                sources.put(norm(nested.getAlias().getName()), "LOGICAL");
            }
        }
    }

    private String norm(String text) {
        return text == null ? "" : text.replace("\"", "").trim().toLowerCase(Locale.ROOT);
    }
}