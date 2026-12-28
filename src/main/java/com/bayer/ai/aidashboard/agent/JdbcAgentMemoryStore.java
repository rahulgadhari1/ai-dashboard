package com.bayer.ai.aidashboard.agent;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Locale;

@Component
@Primary
public class JdbcAgentMemoryStore implements AgentMemoryStore {

    private final JdbcTemplate jdbc;

    public JdbcAgentMemoryStore(@Qualifier("learningJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void initTable() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ai_agent_episode (
                    id BIGSERIAL PRIMARY KEY,
                    connection_id VARCHAR(128) NOT NULL,
                    question TEXT NOT NULL,
                    sql_text TEXT,
                    success BOOLEAN NOT NULL,
                    notes TEXT,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                )
                """);
    }

    @Override
    public void recordEpisode(String connectionId, String question, String sql, boolean success, String notes) {
        jdbc.update("""
                INSERT INTO ai_agent_episode (connection_id, question, sql_text, success, notes)
                VALUES (?, ?, ?, ?, ?)
                """,
                safe(connectionId),
                truncate(question, 2000),
                sql,
                success,
                truncate(notes, 1000)
        );
    }

    @Override
    public List<String> recallLessons(String connectionId, String question, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 25));
        return jdbc.query("""
                SELECT success, question, notes
                FROM ai_agent_episode
                WHERE lower(connection_id) = lower(?)
                ORDER BY id DESC
                LIMIT ?
                """,
                (rs, rowNum) -> (rs.getBoolean("success") ? "SUCCESS" : "FAILURE")
                        + " | q=" + truncate(rs.getString("question"), 120)
                        + (rs.getString("notes") == null ? "" : " | notes=" + truncate(rs.getString("notes"), 240)),
                safe(connectionId),
                safeLimit
        );
    }

    private String safe(String v) {
        return (v == null || v.isBlank()) ? "default" : v.trim().toLowerCase(Locale.ROOT);
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        String clean = s.replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max) + "...";
    }
}