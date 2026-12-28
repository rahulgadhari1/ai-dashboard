package com.bayer.ai.aidashboard.agent;

@FunctionalInterface
public interface AgentStepListener {
    AgentStepListener NOOP = step -> {};
    void onStep(AgentStepResult step);
}