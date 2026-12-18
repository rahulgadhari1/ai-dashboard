package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.SchemaSnapshot;
import com.bayer.ai.aidashboard.adaptive.SchemaKnowledgeService;
import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.*;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@RequiredArgsConstructor
public class SqlMetadataValidator {
    private final SchemaMetadataService legacy;
    private final SchemaKnowledgeService knowledge;
    public ValidationResult validate(String sql) { return check(sql, null); }
    public ValidationResult validate(String connectionId, String sql) { return check(sql, knowledge.current(connectionId)); }
    private ValidationResult check(String sql, SchemaSnapshot snapshot) {
        if (sql == null || sql.isBlank()) return ValidationResult.failure("SQL cannot be empty");
        List<String> errors = new ArrayList<>();
        try {
            if (!(CCJSqlParserUtil.parse(sql) instanceof Select select)) return ValidationResult.failure("SELECT required");
            inspect(select, Set.of(), snapshot, errors);
        } catch (Exception ex) { errors.add("SQL metadata parsing failed: " + ex.getMessage()); }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(errors));
        return unique.isEmpty() ? ValidationResult.success() : ValidationResult.failure(unique);
    }
    private void inspect(Select select, Set<String> inherited, SchemaSnapshot snapshot, List<String> errors) {
        Set<String> ctes = new LinkedHashSet<>(inherited);
        if (select.getWithItemsList() != null) for (WithItem w : select.getWithItemsList()) {
            if (w.getSelect() != null) inspect(w.getSelect(), ctes, snapshot, errors);
            if (w.getAlias() != null) ctes.add(norm(w.getAlias().getName()));
        }
        PlainSelect plain = select.getPlainSelect();
        if (plain == null) return;
        source(plain.getFromItem(), ctes, snapshot, errors);
        if (plain.getJoins() != null) for (Join join : plain.getJoins()) source(join.getRightItem(), ctes, snapshot, errors);
    }
    private void source(FromItem from, Set<String> ctes, SchemaSnapshot snapshot, List<String> errors) {
        if (from instanceof Table table) {
            if (ctes.contains(norm(table.getName()))) return;
            boolean exists = snapshot == null ? legacy.tableExists(table.getName()) : snapshot.tables().stream().anyMatch(t ->
                    norm(t.name()).equals(norm(table.getName())) &&
                            (table.getSchemaName() == null || norm(t.schema()).equals(norm(table.getSchemaName()))));
            if (!exists) errors.add("Invalid physical table: " + table.getFullyQualifiedName());
        } else if (from instanceof ParenthesedSelect nested && nested.getSelect() != null) inspect(nested.getSelect(), ctes, snapshot, errors);
    }
    public String buildValidationPrompt(ValidationResult result) {
        return result == null || result.isValid() ? "" : "SQL validation errors:\n" + String.join("\n", result.getErrors())
                + "\nDATABASE METADATA:\n" + legacy.buildMetadataPrompt();
    }
    private String norm(String s) { return s == null ? "" : s.replace("\"", "").toLowerCase(Locale.ROOT); }
}
