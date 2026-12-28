package com.bayer.ai.aidashboard.agent;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

@Component
public class InMemoryAgentMemoryStore implements AgentMemoryStore {

    private static final int MAX_PER_CONN = 200;
    private final Map<String, Deque<String>> episodes = new ConcurrentHashMap<>();

    @Override
    public void recordEpisode(String connectionId, String question, String sql, boolean success, String notes) {
        String key = safe(connectionId);
        Deque<String> deque = episodes.computeIfAbsent(key, k -> new ConcurrentLinkedDeque<>());
        String entry = (success ? "SUCCESS" : "FAILURE")
                + " | q=" + truncate(question, 120)
                + (notes == null || notes.isBlank() ? "" : " | notes=" + truncate(notes, 240));
        deque.addFirst(entry);
        while (deque.size() > MAX_PER_CONN) {
            deque.pollLast();
        }
    }

    @Override
    public List<String> recallLessons(String connectionId, String question, int limit) {
        Deque<String> deque = episodes.get(safe(connectionId));
        if (deque == null || deque.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String item : deque) {
            out.add(item);
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    private String safe(String v) {
        return v == null ? "default" : v.trim().toLowerCase(Locale.ROOT);
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "...";
    }
}