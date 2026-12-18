package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.AdaptiveSqlEnablementGuard;
import com.bayer.ai.aidashboard.adaptive.AdaptiveSqlOrchestrator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class SqlAgentService {
    private final SchemaDrivenSqlBuilderIntegration existingPipeline;
    private final AdaptiveSqlOrchestrator adaptive;
    private final AdaptiveSqlEnablementGuard guard;

    @Value("${dashboard.adaptive.enabled:true}")
    private boolean adaptiveEnabled;

    @Value("${dashboard.adaptive.default-connection:default}")
    private String defaultConnection;

    public String generateSql(String question) {
        return generateSql(defaultConnection, question);
    }

    public String generateSql(String connectionId, String question) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question required");
        }
        if (connectionId == null || connectionId.isBlank()) {
            throw new IllegalArgumentException("Connection required");
        }
        if (!adaptiveEnabled) {
            if (!defaultConnection.equals(connectionId)) {
                throw new SecurityException("Legacy SQL pipeline is restricted to default connection");
            }
            log.info("Legacy SQL pipeline requested for connection={}", connectionId);
            return existingPipeline.generateSql(question);
        }
        guard.requireAllowed(connectionId);
        log.info("Adaptive SQL generation requested for connection={}, question='{}'", connectionId, question);
        try {
            return adaptive.generate(connectionId, question);
        } catch (RuntimeException ex) {
            if (existingPipeline != null && defaultConnection.equals(connectionId)) {
                log.warn("Adaptive SQL failed for connection={}, falling back to legacy pipeline: {}",
                        connectionId, ex.getMessage());
                return existingPipeline.generateSql(question);
            }
            throw ex;
        }
    }
}