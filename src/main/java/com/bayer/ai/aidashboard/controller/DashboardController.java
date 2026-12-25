package com.bayer.ai.aidashboard.controller;

import com.bayer.ai.aidashboard.Exception.AnalyticalClarificationException;
import com.bayer.ai.aidashboard.model.DashboardResponse;
import com.bayer.ai.aidashboard.model.QueryIntent;
import com.bayer.ai.aidashboard.service.AgentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
public class DashboardController {

    private final AgentService agentService;

    public DashboardController(AgentService agentService) {
        this.agentService = agentService;
    }

    @PostMapping("/analyze")
    public ResponseEntity<DashboardResponse> analyze(@RequestBody Map<String, String> payload) {
        String prompt = payload == null ? null : payload.get("prompt");
        DashboardResponse response = agentService.analyze(prompt);
        if ("ERROR".equalsIgnoreCase(response.getChartType())) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(response);
        }
        return ResponseEntity.ok(response);
    }

    @ExceptionHandler(AnalyticalClarificationException.class)
    public ResponseEntity<DashboardResponse> handleClarification(AnalyticalClarificationException ex) {
        DashboardResponse body = DashboardResponse.builder()
                .prompt(null)
                .sql(null)
                .chartType("CLARIFICATION")
                .intent(QueryIntent.UNKNOWN)
                .recordCount(0)
                .records(Collections.emptyList())
                .insights(List.of(ex.getMessage()))
                .kpis(Collections.emptyMap())
                .widgets(Collections.emptyList())
                .datasets(Collections.emptyMap())
                .build();
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<DashboardResponse> handleValidationOrGenerationError(RuntimeException ex) {
        DashboardResponse body = DashboardResponse.builder()
                .prompt(null)
                .sql(null)
                .chartType("ERROR")
                .intent(QueryIntent.UNKNOWN)
                .recordCount(0)
                .records(Collections.emptyList())
                .insights(List.of(ex.getMessage()))
                .kpis(Collections.emptyMap())
                .widgets(Collections.emptyList())
                .datasets(Collections.emptyMap())
                .build();
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }
}