package com.bayer.ai.aidashboard.adaptive;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;

/** Copies only previously approved, physically compatible definitions to a new schema version. */
@Service
public class SemanticDefinitionReconciliationService {
    private final JdbcTemplate jdbc;
    private final SchemaKnowledgeService knowledge;
    public SemanticDefinitionReconciliationService(@Qualifier("learningJdbcTemplate") JdbcTemplate jdbc,
                                                    SchemaKnowledgeService knowledge) {
        this.jdbc=jdbc; this.knowledge=knowledge;
    }
    public record Result(String fingerprint,int carriedForward,int skipped) {}
    public Result reconcile(String connectionId) {
        SchemaSnapshot snapshot=knowledge.current(connectionId);
        String fingerprint=snapshot.fingerprint();
        List<Source> previous=jdbc.query("""
            SELECT business_term,definition_kind,source_schema,source_table,source_column,aggregation,
                   numerator_term,denominator_term
            FROM ai_semantic_definition
            WHERE connection_id=? AND schema_fingerprint<>? AND status='APPROVED'
            ORDER BY id DESC
            """,(rs,n)->new Source(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),
                rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8)),connectionId,fingerprint);
        Set<String> seen=new HashSet<>();int carried=0,skipped=0;
        for(Source d:previous) {
            String identity=String.join("|",Objects.toString(d.schema(),""),Objects.toString(d.table(),""),
                    Objects.toString(d.column(),""),Objects.toString(d.kind(),""),Objects.toString(d.term(),""));
            if(!seen.add(identity)) continue;
            boolean valid=snapshot.tables().stream().anyMatch(t->Objects.equals(t.schema(),d.schema())
                    && Objects.equals(t.name(),d.table()) && t.columns()!=null
                    && t.columns().stream().anyMatch(c->Objects.equals(c.name(),d.column())));
            if(!valid || !Set.of("DIMENSION","MEASURE").contains(Objects.toString(d.kind(),""))) {skipped++;continue;}
            Integer count=jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_semantic_definition WHERE connection_id=? AND schema_fingerprint=?
                AND source_schema IS NOT DISTINCT FROM ? AND source_table=? AND source_column=? AND definition_kind=?
                """,Integer.class,connectionId,fingerprint,d.schema(),d.table(),d.column(),d.kind());
            if(count!=null && count>0) {skipped++;continue;}
            jdbc.update("""
                INSERT INTO ai_semantic_definition
                (connection_id,schema_fingerprint,business_term,definition_kind,source_schema,source_table,
                 source_column,aggregation,numerator_term,denominator_term,status)
                VALUES (?,?,?,?,?,?,?,?,?,?,'PROPOSED')
                """,connectionId,fingerprint,d.term(),d.kind(),d.schema(),d.table(),d.column(),
                    d.aggregation(),d.numerator(),d.denominator());
            carried++;
        }
        return new Result(fingerprint,carried,skipped);
    }
    private record Source(String term,String kind,String schema,String table,String column,
                          String aggregation,String numerator,String denominator) {}
}
