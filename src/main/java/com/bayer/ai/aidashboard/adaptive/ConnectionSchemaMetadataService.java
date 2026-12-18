package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ConnectionSchemaMetadataService {
    private final SchemaKnowledgeService knowledge;
    public SchemaSnapshot snapshot(String connectionId) { return knowledge.current(connectionId); }
    public boolean tableExists(String connectionId, String schema, String table) {
        return snapshot(connectionId).tables().stream().anyMatch(t -> eq(t.schema(), schema) && eq(t.name(), table));
    }
    public boolean columnExists(String connectionId, String schema, String table, String column) {
        return snapshot(connectionId).tables().stream().filter(t -> eq(t.schema(), schema) && eq(t.name(), table))
            .anyMatch(t -> t.columns().stream().anyMatch(c -> eq(c.name(), column)));
    }
    public List<SchemaSnapshot.TableInfo> owners(String connectionId, String column) {
        return snapshot(connectionId).tables().stream()
            .filter(t -> t.columns().stream().anyMatch(c -> eq(c.name(), column))).toList();
    }
    private boolean eq(String a, String b) { return Objects.equals(a, b); }
}
