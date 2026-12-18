package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class SemanticCatalogService {
    private final JdbcTemplate store;
    public SemanticCatalogService(@Qualifier("learningJdbcTemplate") JdbcTemplate store) { this.store = store; }
    public List<Mapping> approved(String connectionId, String fingerprint) {
        return store.query("SELECT business_term, source_schema, source_table, source_column FROM ai_semantic_mapping WHERE connection_id=? AND schema_fingerprint=? AND status='APPROVED'",
            (rs, i) -> new Mapping(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4)), connectionId, fingerprint);
    }
    public record Mapping(String term, String schema, String table, String column) {}
}
