package com.bayer.ai.aidashboard.adaptive;

import com.bayer.ai.aidashboard.service.SqlSafetyService;
import lombok.RequiredArgsConstructor;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.util.TablesNamesFinder;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Conservative connection-scoped physical table guard. */
@Component
@RequiredArgsConstructor
public class SnapshotSqlValidationGateway implements SqlValidationGateway {
    private final SqlSafetyService safety;

    @Override
    public void validate(String connectionId, SchemaSnapshot snapshot, String sql) {
        if (sql == null || sql.isBlank() || sql.indexOf(';') >= 0) {
            throw new IllegalArgumentException("Expected one SELECT without statement separator");
        }
        String checked = safety.validateAndFix(sql);
        if (!checked.strip().equals(sql.strip())) {
            throw new IllegalArgumentException("SQL safety normalization changed candidate");
        }
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            if (!(statement instanceof Select)) {
                throw new IllegalArgumentException("Only SELECT supported");
            }
            Set<String> allowed = new HashSet<>();
            for (SchemaSnapshot.TableInfo t : snapshot.tables()) {
                allowed.add(t.name().toLowerCase(Locale.ROOT));
                if (t.schema() != null) {
                    allowed.add((t.schema() + "." + t.name()).toLowerCase(Locale.ROOT));
                }
            }
            // Explicit Statement overload avoids ambiguity with Expression overload.
            // Object iteration tolerates raw return types in some JSQLParser versions.
            for (Object rawName : new TablesNamesFinder().getTableList(statement)) {
                String name = String.valueOf(rawName);
                String normalized = name.replace("\"", "").toLowerCase(Locale.ROOT);
                if (!allowed.contains(normalized)) {
                    throw new IllegalArgumentException("Unknown physical source: " + name);
                }
            }
        } catch (net.sf.jsqlparser.JSQLParserException ex) {
            throw new IllegalArgumentException("Invalid SQL syntax", ex);
        }
    }
}
