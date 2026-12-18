package com.bayer.ai.aidashboard.adaptive;

import javax.sql.DataSource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class DatabaseConnectionRegistry {
    private final Map<String, DataSource> sources = new ConcurrentHashMap<>();
    public void register(String connectionId, DataSource source) {
        if (connectionId == null || connectionId.isBlank() || source == null) throw new IllegalArgumentException("connectionId and source required");
        sources.put(connectionId, source);
    }
    public DataSource get(String connectionId) {
        DataSource source = sources.get(connectionId);
        if (source == null) throw new IllegalArgumentException("Unknown authorized connection: " + connectionId);
        return source;
    }
    public void unregister(String connectionId) { sources.remove(connectionId); }
}
