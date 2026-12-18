package com.bayer.ai.aidashboard.service;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.schema.Column;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class SqlColumnLineageService {
    public enum SemanticRole {
        IDENTIFIER,
        ADDITIVE_MEASURE,
        NON_ADDITIVE,
        DIMENSION,
        UNKNOWN
    }
    private static final Pattern NON_ADDITIVE = Pattern.compile("(?i)\\b(NTILE|ROW_NUMBER|RANK|DENSE_RANK|PERCENT_RANK|CUME_DIST|LAG|LEAD|AVG|PERCENTILE_CONT|PERCENTILE_DISC)\\s*\\(");
    private static final Pattern ADDITIVE = Pattern.compile("(?i)\\b(SUM|COUNT)\\s*\\(");
    public Map < String, SemanticRole > classify(String sql) {
        if (sql == null || sql.isBlank()) return Map.of();
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            if (!(statement instanceof Select select)) return Map.of();
            Map < String, SemanticRole > known = new LinkedHashMap < > ();
            inspect(select, known);
            return Collections.unmodifiableMap(known);
        } catch (Exception ex) {
            return Map.of();
        }
    }
    private void inspect(Select select, Map < String, SemanticRole > known) {
        if (select.getWithItemsList() != null)
            for (WithItem item: select.getWithItemsList())
                if (item.getSelect() != null) inspect(item.getSelect(), known);
        PlainSelect plain = select.getPlainSelect();
        if (plain == null || plain.getSelectItems() == null) return;
        for (SelectItem < ? > item : plain.getSelectItems()) {
            Expression expr = item.getExpression();
            if (expr == null) continue;
            String alias = item.getAlias() != null ? item.getAlias().getName() :
                    expr instanceof Column c ? c.getColumnName() : null;
            if (alias == null) continue;
            String text = expr.toString();
            SemanticRole role = NON_ADDITIVE.matcher(text).find() || text.toUpperCase(Locale.ROOT).contains("CASE ") ||
                    text.contains("/") ? SemanticRole.NON_ADDITIVE :
                    ADDITIVE.matcher(text).find() ? SemanticRole.ADDITIVE_MEASURE :
                            expr instanceof Column c ? known.getOrDefault(c.getColumnName().toLowerCase(Locale.ROOT), SemanticRole.UNKNOWN) :
                                    SemanticRole.UNKNOWN;
            known.put(alias.toLowerCase(Locale.ROOT), role);
        }
    }
}