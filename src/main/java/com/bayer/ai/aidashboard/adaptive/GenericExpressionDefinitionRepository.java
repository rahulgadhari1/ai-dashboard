package com.bayer.ai.aidashboard.adaptive;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.*;

@Repository
public class GenericExpressionDefinitionRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    public GenericExpressionDefinitionRepository(@Qualifier("learningJdbcTemplate") JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc; this.mapper = mapper;
    }
    public record Definition(String term, AnalyticalExpression expression, int version) {}
    public record Candidate(long id, String connectionId, String fingerprint, String term,
                            AnalyticalExpression expression, int version, String status) {}
    public List<Definition> approved(String connectionId, String fingerprint) {
        return jdbc.query("""
            SELECT business_term, expression_json, definition_version
            FROM ai_analytical_expression_definition
            WHERE connection_id=? AND schema_fingerprint=? AND status='APPROVED'
            ORDER BY business_term, definition_version DESC
            """, (rs,n) -> new Definition(rs.getString(1), deserialize(rs.getString(2)), rs.getInt(3)),
            connectionId, fingerprint);
    }
    public Map<String,Definition> approvedUnique(String connectionId, String fingerprint) {
        Map<String,Definition> map = new LinkedHashMap<>();
        for (Definition d : approved(connectionId,fingerprint)) map.putIfAbsent(normalize(d.term()),d);
        return Map.copyOf(map);
    }
    public boolean exists(String connectionId, String fingerprint, String term) {
        Integer count = jdbc.queryForObject("""
            SELECT COUNT(*) FROM ai_analytical_expression_definition
            WHERE connection_id=? AND schema_fingerprint=? AND lower(business_term)=lower(?)
            AND status IN ('PENDING','APPROVED')
            """, Integer.class, connectionId,fingerprint,term);
        return count != null && count > 0;
    }
    public boolean propose(String connectionId, String fingerprint, String term, AnalyticalExpression expression) {
        if (exists(connectionId,fingerprint,term)) return false;
        try {
            int version = Objects.requireNonNull(jdbc.queryForObject("""
                SELECT COALESCE(MAX(definition_version),0)+1 FROM ai_analytical_expression_definition
                WHERE connection_id=? AND schema_fingerprint=? AND lower(business_term)=lower(?)
                """, Integer.class,connectionId,fingerprint,term));
            return jdbc.update("""
                INSERT INTO ai_analytical_expression_definition
                (connection_id,schema_fingerprint,business_term,expression_json,definition_version,status)
                VALUES (?,?,?,?,?,'PENDING')
                """,connectionId,fingerprint,term,serialize(expression),version)==1;
        } catch (DuplicateKeyException concurrentInsert) { return false; }
    }
    public List<Candidate> pending(String connectionId, String fingerprint) {
        return jdbc.query("""
            SELECT id,connection_id,schema_fingerprint,business_term,expression_json,definition_version,status
            FROM ai_analytical_expression_definition
            WHERE connection_id=? AND schema_fingerprint=? AND status='PENDING' ORDER BY id
            """,(rs,n)->new Candidate(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4),
                deserialize(rs.getString(5)),rs.getInt(6),rs.getString(7)),connectionId,fingerprint);
    }
    public Optional<Candidate> pendingById(String connectionId, String fingerprint, long id) {
        return pending(connectionId,fingerprint).stream().filter(c->c.id()==id).findFirst();
    }
    public void transition(String connectionId, String fingerprint, long id, String status) {
        if (!Set.of("APPROVED","REJECTED").contains(status)) throw new IllegalArgumentException("Invalid status");
        int updated=jdbc.update("""
            UPDATE ai_analytical_expression_definition SET status=?
            WHERE id=? AND connection_id=? AND schema_fingerprint=? AND status='PENDING'
            """,status,id,connectionId,fingerprint);
        if(updated!=1) throw new IllegalStateException("Candidate missing, stale, or already reviewed");
    }
    private String serialize(AnalyticalExpression e) {
        try { return mapper.writeValueAsString(e); }
        catch(Exception ex){ throw new IllegalStateException("Cannot serialize expression",ex); }
    }
    private AnalyticalExpression deserialize(String json) {
        try { return mapper.readValue(json,AnalyticalExpression.class); }
        catch(Exception ex){ throw new IllegalStateException("Invalid stored expression",ex); }
    }
    private String normalize(String s){ return s.strip().toLowerCase(Locale.ROOT); }
}
