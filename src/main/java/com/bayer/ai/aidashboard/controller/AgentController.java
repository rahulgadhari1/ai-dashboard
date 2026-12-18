package com.bayer.ai.aidashboard.controller;

import com.bayer.ai.aidashboard.dto.ChatRequest;
import com.bayer.ai.aidashboard.model.DashboardResponse;
import com.bayer.ai.aidashboard.service.AgentService;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agent")
@CrossOrigin(origins = "*")
public class AgentController {

    private final AgentService agentService;

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    @PostMapping
    public DashboardResponse process(
            @RequestBody ChatRequest request) {

        return agentService.analyze(
                request.getMessage());
    }
}