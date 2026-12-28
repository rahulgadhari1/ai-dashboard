package com.bayer.ai.aidashboard.agent;

public record AgentStepResult(
        int step,
        String thought,
        String toolName,
        String status,        // OBSERVED | CANDIDATE | VALID | INVALID | ERROR | FINAL
        String candidateSql,
        String sqlHash,
        String observation
) {}