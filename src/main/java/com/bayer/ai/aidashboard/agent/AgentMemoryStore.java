package com.bayer.ai.aidashboard.agent;

import java.util.List;

public interface AgentMemoryStore {
    void recordEpisode(String connectionId, String question, String sql, boolean success, String notes);
    List<String> recallLessons(String connectionId, String question, int limit);
}