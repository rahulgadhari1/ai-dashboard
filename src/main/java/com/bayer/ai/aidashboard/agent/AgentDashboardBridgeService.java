package com.bayer.ai.aidashboard.agent;

import com.bayer.ai.aidashboard.model.DashboardResponse;
import com.bayer.ai.aidashboard.service.AgentService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@Primary
@RequiredArgsConstructor
public class AgentDashboardBridgeService {

    private final AutonomousSqlAgentService autonomousSqlAgentService;
    private final AgentService delegateAgentService;

    @Value("${dashboard.adaptive.default-connection:default}")
    private String defaultConnectionId;

    public DashboardResponse analyzeWithAgent(String message) {
        return analyzeWithAgent(UUID.randomUUID().toString(), defaultConnectionId, message);
    }

    public DashboardResponse analyzeWithAgent(String sessionId, String connectionId, String message) {
        AgentContext context = autonomousSqlAgentService.run(sessionId, connectionId, message);
        // Pass the validated SQL (or original message if null) into your existing DashboardResponse pipeline
        String inputForResponse = (context.finalSql() != null && !context.finalSql().isBlank())
                ? context.finalSql()
                : message;
        return delegateAgentService.analyze(inputForResponse);
    }
}