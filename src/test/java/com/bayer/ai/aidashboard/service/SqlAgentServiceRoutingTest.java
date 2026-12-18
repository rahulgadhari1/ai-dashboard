package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SqlAgentServiceRoutingTest {
    private SchemaDrivenSqlBuilderIntegration legacy;
    private AdaptiveSqlOrchestrator adaptive;
    private SqlAgentService agent;

    @BeforeEach
    void setup() {
        legacy = mock(SchemaDrivenSqlBuilderIntegration.class);
        adaptive = mock(AdaptiveSqlOrchestrator.class);
        agent = new SqlAgentService(legacy, adaptive,
                new AdaptiveSqlEnablementGuard(true, "default"));
        ReflectionTestUtils.setField(agent, "defaultConnection", "default");
    }

    @Test
    void enabledRoutesToAdaptiveOnly() {
        ReflectionTestUtils.setField(agent, "adaptiveEnabled", true);
        when(adaptive.generate("default", "show sales")).thenReturn("SELECT 1");
        assertEquals("SELECT 1", agent.generateSql("default", "show sales"));
        verifyNoInteractions(legacy);
    }

    @Test
    void enabledRejectsUnapprovedConnectionBeforeGeneration() {
        ReflectionTestUtils.setField(agent, "adaptiveEnabled", true);
        assertThrows(SecurityException.class, () -> agent.generateSql("other", "show sales"));
        verifyNoInteractions(legacy, adaptive);
    }

    @Test
    void disabledUsesLegacyOnlyForDefault() {
        ReflectionTestUtils.setField(agent, "adaptiveEnabled", false);
        when(legacy.generateSql("show sales")).thenReturn("SELECT 2");
        assertEquals("SELECT 2", agent.generateSql("show sales"));
        assertThrows(SecurityException.class, () -> agent.generateSql("other", "show sales"));
        verifyNoInteractions(adaptive);
    }

    @Test
    void blankQuestionRejected() {
        ReflectionTestUtils.setField(agent, "adaptiveEnabled", true);
        assertThrows(IllegalArgumentException.class, () -> agent.generateSql("default", " "));
        verifyNoInteractions(legacy, adaptive);
    }
}