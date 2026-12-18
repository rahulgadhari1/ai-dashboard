package com.bayer.ai.aidashboard.controller;

import com.bayer.ai.aidashboard.model.DashboardResponse;
import com.bayer.ai.aidashboard.service.AgentService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
public class DashboardController {

private final AgentService agentService;

public DashboardController(
        AgentService agentService) {

    this.agentService = agentService;
}

@PostMapping("/analyze")
public DashboardResponse analyze(@RequestBody Map<String,String> payload) {

    return agentService.analyze(
            payload.get("prompt"));
}
}
