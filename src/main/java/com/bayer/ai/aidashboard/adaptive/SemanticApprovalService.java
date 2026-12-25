package com.bayer.ai.aidashboard.adaptive;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** Called only by an authenticated administrative workflow, never by an LLM. */
@Service
public class SemanticApprovalService {

    private static final Set<String> ALLOWED_MEASURE_AGGREGATIONS = Set.of(
            "SUM", "AVG", "MIN", "MAX", "COUNT", "COUNT_DISTINCT"
    );

    private final SchemaKnowledgeService knowledge;
    private final JdbcTemplate learningJdbcTemplate;

    public SemanticApprovalService(
            SchemaKnowledgeService knowledge,
            @Qualifier("learningJdbcTemplate") JdbcTemplate learningJdbcTemplate
    ) {
        this.knowledge = knowledge;
        this.learningJdbcTemplate = learningJdbcTemplate;
    }

    public record Candidate(
            long id, String term, String kind, String schema, String table,
            String column, String aggregation, String status
    ) {}

    public List<Candidate> proposals(String connectionId) {
        String fingerprint = knowledge.current(connectionId).fingerprint();
        return learningJdbcTemplate.query("""
                SELECT id, business_term, definition_kind, source_schema, source_table,
                       source_column, aggregation, status
                FROM ai_semantic_definition
                WHERE connection_id = ? AND schema_fingerprint = ? AND status = 'PROPOSED'
                ORDER BY source_table, source_column, id
                """,
                (rs, row) -> new Candidate(
                        rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6),
                        rs.getString(7), rs.getString(8)
                ),
                connectionId, fingerprint);
    }

    public void approve(String connectionId, long id, String approvedBusinessTerm, String aggregation) {
        if (approvedBusinessTerm == null || approvedBusinessTerm.isBlank() || approvedBusinessTerm.length() > 255) {
            throw new IllegalArgumentException("Approved business term required (max 255 characters)");
        }

        SchemaSnapshot snapshot = knowledge.current(connectionId);
        List<Candidate> candidates = learningJdbcTemplate.query("""
                SELECT id, business_term, definition_kind, source_schema, source_table,
                       source_column, aggregation, status
                FROM ai_semantic_definition
                WHERE id = ? AND connection_id = ? AND schema_fingerprint = ? AND status = 'PROPOSED'
                """,
                (rs, n) -> new Candidate(
                        rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6),
                        rs.getString(7), rs.getString(8)
                ),
                id, connectionId, snapshot.fingerprint());

        if (candidates.size() != 1) {
            throw new IllegalArgumentException("Proposal missing, stale, or not pending");
        }
        Candidate c = candidates.get(0);

        boolean exists = snapshot.tables().stream().anyMatch(t ->
                Objects.equals(t.schema(), c.schema())
                        && Objects.equals(t.name(), c.table())
                        && t.columns().stream().anyMatch(col -> Objects.equals(col.name(), c.column())));
        if (!exists) {
            throw new IllegalArgumentException("Physical column no longer exists in current snapshot");
        }

        String agg = normalizeAggregation(aggregation);
        if ("MEASURE".equalsIgnoreCase(c.kind())) {
            if (agg == null || !ALLOWED_MEASURE_AGGREGATIONS.contains(agg)) {
                throw new IllegalArgumentException(
                        "Measure approval requires reviewed aggregation: " + ALLOWED_MEASURE_AGGREGATIONS
                );
            }
        } else if (agg != null) {
            throw new IllegalArgumentException("Dimensions cannot have an aggregation");
        }

        int updated = learningJdbcTemplate.update("""
                UPDATE ai_semantic_definition
                SET business_term = ?, aggregation = ?, status = 'APPROVED'
                WHERE id = ? AND connection_id = ? AND schema_fingerprint = ? AND status = 'PROPOSED'
                """,
                approvedBusinessTerm.trim(), agg, id, connectionId, snapshot.fingerprint());
        if (updated != 1) {
            throw new IllegalStateException("Proposal changed during approval");
        }
        evictCache(connectionId);
    }

    public void reject(String connectionId, long id) {
        String fingerprint = knowledge.current(connectionId).fingerprint();
        int updated = learningJdbcTemplate.update("""
                UPDATE ai_semantic_definition
                SET status = 'REJECTED'
                WHERE id = ? AND connection_id = ? AND schema_fingerprint = ? AND status = 'PROPOSED'
                """,
                id, connectionId, fingerprint);
        if (updated != 1) {
            throw new IllegalArgumentException("Proposal missing, stale, or not pending");
        }
        evictCache(connectionId);
    }

    public void evictCache(String connectionId) {
        if (knowledge != null && connectionId != null && !connectionId.isBlank()) {
            knowledge.invalidate(connectionId);
        }
    }

    public static String normalizeAggregation(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
        if ("NONE".equals(normalized) || "NULL".equals(normalized)) {
            return null;
        }
        return normalized;
    }
}