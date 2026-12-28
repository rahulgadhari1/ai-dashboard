package com.bayer.ai.aidashboard.agent;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration(proxyBeanMethods = false)
public class AgentConfiguration {

    @Bean
    public ToolCallbackProvider sqlAgentToolCallbackProvider(@Lazy AgentSqlTools agentSqlTools) {
        return MethodToolCallbackProvider.builder()
                .toolObjects(agentSqlTools)
                .build();
    }
}