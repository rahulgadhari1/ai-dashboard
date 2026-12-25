package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Connection-scoped cache. Fingerprints are derived by the metadata discovery service. */
@Service
@RequiredArgsConstructor
public class SchemaKnowledgeService {
    private final JdbcSchemaDiscoveryService discovery;
    private final Map<String,SchemaSnapshot> cache=new ConcurrentHashMap<>();
    public SchemaSnapshot current(String connectionId) {
        return cache.computeIfAbsent(connectionId, discovery::discover);
    }
    public SchemaSnapshot refresh(String connectionId) {
        SchemaSnapshot snapshot=discovery.discover(connectionId);
        cache.put(connectionId,snapshot);
        return snapshot;
    }
    public void invalidate(String connectionId) {cache.remove(connectionId);}
}
