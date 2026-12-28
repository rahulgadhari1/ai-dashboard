package com.bayer.ai.aidashboard.agent;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class AgentSessionStore {

    private static final long SESSION_TTL_SEC = 3600L;

    public record DrillDownSnapshot(
            String sessionId,
            String connectionId,
            String lastQuestion,
            String lastSql,
            Map<String, String> activeFilters,
            List<AgentStepResult> lastSteps,
            long updatedAtEpochSec
    ) {}

    private final Map<String, DrillDownSnapshot> sessions = new ConcurrentHashMap<>();

    public Optional<DrillDownSnapshot> get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        DrillDownSnapshot snap = sessions.get(sessionId);
        if (snap == null) {
            return Optional.empty();
        }
        if (Instant.now().getEpochSecond() - snap.updatedAtEpochSec() > SESSION_TTL_SEC) {
            sessions.remove(sessionId);
            return Optional.empty();
        }
        return Optional.of(snap);
    }

    public void save(
            String sessionId,
            String connectionId,
            String question,
            String sql,
            Map<String, String> filters,
            List<AgentStepResult> steps
    ) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        if (sessions.size() > 2048) {
            sessions.clear();
        }
        sessions.put(sessionId, new DrillDownSnapshot(
                sessionId,
                connectionId,
                question,
                sql,
                filters == null ? Map.of() : Map.copyOf(filters),
                steps == null ? List.of() : List.copyOf(steps),
                Instant.now().getEpochSecond()
        ));
    }

    public String composeFollowUpPrompt(String sessionId, String question, Map<String, String> drillDownFilters) {
        String cleanQuestion = question == null ? "" : question.replaceFirst("^(?i)(CURRENT_QUESTION:\\s*)+", "").trim();
        Optional<DrillDownSnapshot> prevOpt = get(sessionId);

        StringBuilder sb = new StringBuilder();
        sb.append(cleanQuestion);

        if (prevOpt.isPresent()) {
            DrillDownSnapshot prev = prevOpt.get();
            String prevQ = prev.lastQuestion() == null ? "" : prev.lastQuestion().trim();
            if (!prevQ.isBlank() && !cleanQuestion.toLowerCase().contains(prevQ.toLowerCase())) {
                sb.append(" | Prior topic: ").append(prevQ);
            }
        }

        if (drillDownFilters != null && !drillDownFilters.isEmpty()) {
            String filterText = drillDownFilters.entrySet().stream()
                    .filter(e -> e.getValue() != null && !e.getValue().isBlank())
                    .map(e -> e.getKey() + "=" + e.getValue().trim())
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");
            if (!filterText.isBlank()) {
                sb.append(" | Filters: ").append(filterText);
            }
        }
        return sb.toString();
    }
}