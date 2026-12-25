package com.bayer.ai.aidashboard.adaptive;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Repository
public class SemanticDefinitionRepository {

    private final JdbcTemplate jdbc;

    public SemanticDefinitionRepository(@Qualifier("learningJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Definition> approved(String connectionId, String fingerprint) {
        return jdbc.query("""
                SELECT business_term, definition_kind, source_schema, source_table, source_column,
                       aggregation, numerator_term, denominator_term
                FROM ai_semantic_definition
                WHERE connection_id=? AND schema_fingerprint=? AND status='APPROVED'
                ORDER BY business_term, id
                """, (rs, n) -> new Definition(
                rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6),
                rs.getString(7), rs.getString(8)
        ), connectionId, fingerprint);
    }

    public Map<String, Definition> approvedUniqueByTerm(String connectionId, String fingerprint) {
        Map<String, Definition> result = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (Definition definition : approved(connectionId, fingerprint)) {
            if (definition.term() == null || definition.term().isBlank()) continue;
            String key = definition.term().strip().toLowerCase(Locale.ROOT);
            if (result.putIfAbsent(key, definition) != null) ambiguous.add(key);
        }
        ambiguous.forEach(result::remove);
        return Collections.unmodifiableMap(result);
    }

    /**
     * Auto-inserts or promotes a derived semantic definition to APPROVED using the learning JDBC datasource.
     */
    public void upsertApproved(
            String connectionId,
            String fingerprint,
            String businessTerm,
            String kind,
            String schema,
            String table,
            String column,
            String aggregation
    ) {
        if (businessTerm == null || businessTerm.isBlank() || table == null || table.isBlank() || column == null || column.isBlank()) {
            return;
        }
        int updated = jdbc.update("""
                UPDATE ai_semantic_definition
                SET definition_kind = ?, aggregation = ?, status = 'APPROVED'
                WHERE connection_id = ?
                  AND schema_fingerprint = ?
                  AND lower(business_term) = lower(?)
                  AND coalesce(source_schema, '') = coalesce(?, '')
                  AND lower(source_table) = lower(?)
                  AND lower(source_column) = lower(?)
                """, kind, aggregation, connectionId, fingerprint, businessTerm, schema, table, column);

        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO ai_semantic_definition (
                        connection_id, schema_fingerprint, business_term, definition_kind,
                        source_schema, source_table, source_column, aggregation, status
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'APPROVED')
                    """, connectionId, fingerprint, businessTerm, kind, schema, table, column, aggregation);
        }
    }

    /**
     * Self-learning hook: promotes any non-APPROVED semantic rows matching the validated SQL's tables/columns.
     */
    public int promoteUsedDefinitions(String connectionId, String fingerprint, Set<String> tableColumnPairs) {
        if (tableColumnPairs == null || tableColumnPairs.isEmpty()) {
            return 0;
        }
        int promoted = 0;
        for (String pair : tableColumnPairs) {
            int dot = pair.indexOf('.');
            if (dot <= 0 || dot >= pair.length() - 1) continue;
            String table = pair.substring(0, dot).toLowerCase(Locale.ROOT);
            String column = pair.substring(dot + 1).toLowerCase(Locale.ROOT);
            promoted += jdbc.update("""
                    UPDATE ai_semantic_definition
                    SET status = 'APPROVED'
                    WHERE connection_id = ?
                      AND schema_fingerprint = ?
                      AND status <> 'APPROVED'
                      AND lower(source_table) = ?
                      AND lower(source_column) = ?
                    """, connectionId, fingerprint, table, column);
        }
        return promoted;
    }

    public record Definition(
            String term,
            String kind,
            String schema,
            String table,
            String column,
            String aggregation,
            String numerator,
            String denominator
    ) {}
}