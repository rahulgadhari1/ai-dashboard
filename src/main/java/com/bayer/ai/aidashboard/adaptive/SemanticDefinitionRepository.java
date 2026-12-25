package com.bayer.ai.aidashboard.adaptive;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public class SemanticDefinitionRepository {
    private final JdbcTemplate jdbc;
    public SemanticDefinitionRepository(@Qualifier("learningJdbcTemplate") JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public List<Definition> approved(String connectionId, String fingerprint) {
        return jdbc.query("""
            SELECT business_term, definition_kind, source_schema, source_table, source_column,
                   aggregation, numerator_term, denominator_term
            FROM ai_semantic_definition
            WHERE connection_id=? AND schema_fingerprint=? AND status='APPROVED'
            ORDER BY business_term, id
            """, (rs, n) -> new Definition(rs.getString(1), rs.getString(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)),
            connectionId, fingerprint);
    }
    public java.util.Map<String, Definition> approvedUniqueByTerm(String connectionId, String fingerprint) {
        java.util.Map<String, Definition> result = new java.util.LinkedHashMap<>();
        java.util.Set<String> ambiguous = new java.util.HashSet<>();
        for (Definition definition : approved(connectionId, fingerprint)) {
            if (definition.term() == null || definition.term().isBlank()) continue;
            String key = definition.term().strip().toLowerCase(java.util.Locale.ROOT);
            if (result.putIfAbsent(key, definition) != null) ambiguous.add(key);
        }
        ambiguous.forEach(result::remove);
        return java.util.Collections.unmodifiableMap(result);
    }
    public record Definition(String term, String kind, String schema, String table, String column,
                             String aggregation, String numerator, String denominator) {}
}
