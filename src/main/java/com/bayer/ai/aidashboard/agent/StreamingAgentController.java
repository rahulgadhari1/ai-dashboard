package com.bayer.ai.aidashboard.agent;

import com.bayer.ai.aidashboard.model.DashboardResponse;
import com.bayer.ai.aidashboard.service.AgentService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/agent/stream")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
@Slf4j
public class StreamingAgentController {

    private final AutonomousSqlAgentService agentService;
    private final AgentSessionStore sessionStore;
    private final AgentService dashboardAgentService;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    @Value("${agent.stream.timeout-ms:600000}")
    private long streamTimeoutMs;

    @Value("${agent.stream.default-connection:default}")
    private String defaultConnectionId;

    public record StreamRequest(
            String sessionId,
            String connectionId,
            String message,
            Map<String, String> drillDownFilters,
            boolean includeDashboard
    ) {}

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody StreamRequest req) {
        SseEmitter emitter = new SseEmitter(streamTimeoutMs);
        AtomicBoolean terminalSent = new AtomicBoolean(false);

        emitter.onTimeout(() -> {
            if (terminalSent.compareAndSet(false, true)) {
                emitter.complete();
            }
        });
        emitter.onError(ex -> terminalSent.set(true));

        String sessionId = (req.sessionId() == null || req.sessionId().isBlank())
                ? UUID.randomUUID().toString()
                : req.sessionId().trim();
        String connectionId = (req.connectionId() == null || req.connectionId().isBlank())
                ? defaultConnectionId
                : req.connectionId().trim();

        executor.submit(() -> {
            try {
                String effectiveQuestion = sessionStore.composeFollowUpPrompt(
                        sessionId, req.message(), req.drillDownFilters()
                );

                sendEvent(emitter, "session", Map.of(
                        "sessionId", sessionId,
                        "connectionId", connectionId
                ));

                AutonomousSqlAgentService.AgentRunResult result = agentService.runFull(
                        sessionId,
                        connectionId,
                        effectiveQuestion,
                        step -> sendEvent(emitter, "step", step)
                );

                sessionStore.save(
                        sessionId,
                        connectionId,
                        req.message(),
                        result.context().finalSql(),
                        req.drillDownFilters(),
                        result.context().history()
                );

                if (req.includeDashboard()) {
                    DashboardResponse resp = dashboardAgentService.buildDashboard(effectiveQuestion, result);
                    sendEvent(emitter, "complete", resp);
                } else {
                    sendEvent(emitter, "complete", Map.of(
                            "mode", result.mode().name(),
                            "sql", result.context().finalSql() == null ? "" : result.context().finalSql(),
                            "steps", result.context().history().size()
                    ));
                }

                if (terminalSent.compareAndSet(false, true)) {
                    emitter.complete();
                }
            } catch (Exception ex) {
                log.warn("SSE stream failed for session={}: {}", sessionId, ex.getMessage());
                sendEvent(emitter, "error", Map.of(
                        "sessionId", sessionId,
                        "message", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()
                ));
                if (terminalSent.compareAndSet(false, true)) {
                    emitter.complete();
                }
            }
        });

        return emitter;
    }

    private void sendEvent(SseEmitter emitter, String name, Object payload) {
        try {
            emitter.send(SseEmitter.event().name(name).data(payload));
        } catch (Exception ex) {
            log.debug("Failed to send SSE event '{}': {}", name, ex.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}