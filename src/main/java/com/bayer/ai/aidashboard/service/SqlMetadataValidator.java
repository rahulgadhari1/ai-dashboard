package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.SchemaKnowledgeService;
import com.bayer.ai.aidashboard.adaptive.SchemaSnapshot;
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

    public ValidationResult validate(String sql) {
        return check(sql, null);
    }

    public ValidationResult validate(String connectionId, String sql) {
        SchemaSnapshot snapshot = (knowledge == null || connectionId == null || connectionId.isBlank())
                ? null
                : knowledge.current(connectionId);
        return check(sql, snapshot);
    }

    private ValidationResult check(String sql, SchemaSnapshot snapshot) {
        if (sql == null || sql.isBlank()) {
            return ValidationResult.failure("SQL cannot be empty");
        }
        List<String> errors = new ArrayList<>();
        try {
            if (!(CCJSqlParserUtil.parse(sql) instanceof Select select)) {
                return ValidationResult.failure("SELECT required");
            }
            inspect(select, Set.of(), snapshot, errors);
        } catch (Exception ex) {
            errors.add("SQL metadata parsing failed: " + ex.getMessage());
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(errors));
        return unique.isEmpty() ? ValidationResult.success() : ValidationResult.failure(unique);
    }

    private void inspect(
            Select select,
            Set<String> inheritedCtes,
            SchemaSnapshot snapshot,
            List<String> errors
    ) {
        if (select == null) {
            return;
        }
        Set<String> ctes = new LinkedHashSet<>(inheritedCtes);
        if (select.getWithItemsList() != null) {
            for (WithItem w : select.getWithItemsList()) {
                if (w.getSelect() != null) {
                    inspect(w.getSelect(), ctes, snapshot, errors);
                }
                if (w.getAlias() != null && w.getAlias().getName() != null) {
                    ctes.add(norm(w.getAlias().getName()));
                }
            }
        }

        if (select instanceof ParenthesedSelect ps) {
            inspect(ps.getSelect(), ctes, snapshot, errors);
            return;
        }

        if (select instanceof SetOperationList setOp) {
            if (setOp.getSelects() != null) {
                for (Select branch : setOp.getSelects()) {
                    inspect(branch, ctes, snapshot, errors);
                }
            }
            return;
        }

        if (!(select instanceof PlainSelect plain)) {
            return;
        }

        source(plain.getFromItem(), ctes, snapshot, errors);
        if (plain.getJoins() != null) {
            for (Join join : plain.getJoins()) {
                source(join.getRightItem(), ctes, snapshot, errors);
            }
        }
    }

    private void source(
            FromItem from,
            Set<String> ctes,
            SchemaSnapshot snapshot,
            List<String> errors
    ) {
        if (from == null) {
            return;
        }
        if (from instanceof Table table) {
            String tableName = norm(table.getName());
            if (tableName.isBlank() || ctes.contains(tableName)) {
                return;
            }
            boolean exists;
            if (snapshot != null && snapshot.tables() != null) {
                String expectedSchema = norm(table.getSchemaName());
                exists = snapshot.tables().stream().anyMatch(t ->
                        norm(t.name()).equals(tableName)
                                && (expectedSchema.isBlank() || norm(t.schema()).equals(expectedSchema)));
            } else if (legacy != null) {
                exists = legacy.tableExists(table.getName());
            } else {
                exists = true;
            }
            if (!exists) {
                errors.add("Invalid physical table: " + table.getFullyQualifiedName());
            }
        } else if (from instanceof ParenthesedSelect nested && nested.getSelect() != null) {
            inspect(nested.getSelect(), ctes, snapshot, errors);
        }
    }

    public String buildValidationPrompt(ValidationResult result) {
        if (result == null || result.isValid()) {
            return "";
        }
        String metadata = legacy == null ? "" : legacy.buildMetadataPrompt();
        return "SQL validation errors:\n" + String.join("\n", result.getErrors())
                + (metadata.isBlank() ? "" : "\nDATABASE METADATA:\n" + metadata);
    }

    private String norm(String s) {
        return s == null ? "" : s.replace("\"", "").trim().toLowerCase(Locale.ROOT);
    }
}