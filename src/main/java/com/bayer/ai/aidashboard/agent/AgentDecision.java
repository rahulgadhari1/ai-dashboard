package com.bayer.ai.aidashboard.agent;

import java.util.Map;

public record AgentDecision(
        Action action,
        String thought,
        String toolName,
        Map<String, String> arguments,
        String finalSql,
        String reason
) {
    public enum Action {
        CALL_TOOL,
        FINAL_ANSWER,
        ABSTAIN
    }
}