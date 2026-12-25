package com.bayer.ai.aidashboard.adaptive;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/** Proposes physical-column concepts from current schema metadata without hardcoded domain names. */
@Service
public class SemanticBootstrapService {
    private final SchemaKnowledgeService knowledge;
    private final JdbcTemplate learningJdbcTemplate;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SemanticDefinitionReconciliationService reconciliation;

    @Value("${dashboard.adaptive.bootstrap-status:PROPOSED}")
    private String bootstrapStatus;

    public SemanticBootstrapService(
            SchemaKnowledgeService knowledge,
            @Qualifier("learningJdbcTemplate") JdbcTemplate learningJdbcTemplate) {
        this.knowledge = knowledge;
        this.learningJdbcTemplate = learningJdbcTemplate;
    }

    public record BootstrapResult(String connectionId, String fingerprint, int inserted, int existing) {}

    public BootstrapResult bootstrap(String connectionId) {
        SchemaSnapshot snapshot = knowledge.current(connectionId);
        if (reconciliation != null) reconciliation.reconcile(connectionId);
        String targetStatus = normalizeStatus(bootstrapStatus);
        int inserted = 0, existing = 0;

        for (SchemaSnapshot.TableInfo table : snapshot.tables()) {
            if (!"TABLE".equalsIgnoreCase(table.type()) && !"VIEW".equalsIgnoreCase(table.type())) {
                continue;
            }
            for (SchemaSnapshot.ColumnInfo col : table.columns()) {
                String type = col.jdbcType() == null ? "" : col.jdbcType().toLowerCase(Locale.ROOT);
                String name = col.name().toLowerCase(Locale.ROOT);
                boolean isIdentifier = name.equals("id") || name.endsWith("_id") || name.endsWith("_key");
                boolean isNumeric = type.matches(".*(int|numeric|decimal|double|float|real|money).*");

                String kind;
                String aggregation = null;
                if (isIdentifier || type.contains("uuid") || type.contains("bool") || !isNumeric) {
                    kind = "DIMENSION";
                } else {
                    kind = "MEASURE";
                    aggregation = "SUM";
                }

                String term = col.name().replace('_', ' ').trim();
                Integer count = learningJdbcTemplate.queryForObject("""
                        SELECT COUNT(*) FROM ai_semantic_definition
                        WHERE connection_id=? AND schema_fingerprint=? AND source_schema IS NOT DISTINCT FROM ?
                        AND source_table=? AND source_column=? AND definition_kind=?
                        """,
                        Integer.class,
                        connectionId, snapshot.fingerprint(), table.schema(), table.name(), col.name(), kind);

                if (count != null && count > 0) {
                    existing++;
                    continue;
                }

                learningJdbcTemplate.update("""
                        INSERT INTO ai_semantic_definition
                        (connection_id, schema_fingerprint, business_term, definition_kind,
                         source_schema, source_table, source_column, aggregation, status)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        """,
                        connectionId, snapshot.fingerprint(), term, kind,
                        table.schema(), table.name(), col.name(), aggregation, targetStatus);
                inserted++;
            }
        }
        return new BootstrapResult(connectionId, snapshot.fingerprint(), inserted, existing);
    }

    private String normalizeStatus(String status) {
        if (status == null) {
            return "PROPOSED";
        }
        String upper = status.trim().toUpperCase(Locale.ROOT);
        return ("APPROVED".equals(upper) || "PROPOSED".equals(upper)) ? upper : "PROPOSED";
    }
}
