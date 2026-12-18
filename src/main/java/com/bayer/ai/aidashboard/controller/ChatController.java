package com.bayer.ai.aidashboard.controller;

import com.bayer.ai.aidashboard.dto.ChatRequest;
import com.bayer.ai.aidashboard.model.DashboardResponse;
import com.bayer.ai.aidashboard.service.AgentService;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/chat")
@CrossOrigin(origins = "*")
public class ChatController {

    private final AgentService agentService;

    public ChatController(AgentService agentService) {
        this.agentService = agentService;
    }

    @PostMapping
    public DashboardResponse chat(
            @RequestBody ChatRequest request) {

        return agentService.analyze(
                request.getMessage());
    }
}