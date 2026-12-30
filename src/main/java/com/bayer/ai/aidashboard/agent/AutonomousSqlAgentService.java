package com.bayer.ai.aidashboard.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
@Slf4j
public class AutonomousSqlAgentService {

    public enum ResolutionMode {
        DATABASE,
        FILE_SEARCH,
        FILE_ANALYSIS,
        ABSTAIN
    }

    public record AgentRunResult(
            AgentContext context,
            ResolutionMode mode,
            String resolvedPath,
            String rawPayloadJson
    ) {}

    private static final String TOOL_DISCOVER_SOURCES = "discoversources";
    private static final String TOOL_RESOLVE_FILE = "resolvefile";
    private static final String TOOL_ANALYZE_FILE_PATH = "analyzefilepath";
    private static final String TOOL_INSPECT_SCHEMA = "inspectschema";
    private static final String TOOL_RESOLVE_SEMANTICS = "resolvesemantics";
    private static final String TOOL_BUILD_CTE_SKELETON = "buildcteskeleton";
    private static final String TOOL_GENERATE_SQL_CANDIDATE = "generatesqlcandidate";
    private static final String TOOL_VALIDATE_SQL_CANDIDATE = "validatesqlcandidate";
    private static final String TOOL_EXECUTE_SQL = "executesql";

    private static final String STATUS_VALID = "VALID";
    private static final String STATUS_INVALID = "INVALID";
    private static final String STATUS_ERROR = "ERROR";
    private static final String STATUS_FINAL = "FINAL";
    private static final String STATUS_OBSERVED = "OBSERVED";
    private static final String ACTION_FINAL_ANSWER = "FINAL_ANSWER";
    private static final String ACTION_ABSTAIN = "ABSTAIN";

    private static final Pattern STRAY_ESCAPED_QUOTE_BEFORE_KEY =
            Pattern.compile("\\\\\"([a-zA-Z0-9_]+\"\\s*:)");

    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;
    private final AgentSqlTools tools;
    private final AgentMemoryStore memoryStore;

    private final Map<String, AgentDecision> decisionCache = new ConcurrentHashMap<>();

    @Value("${agent.sql.max-steps:6}")
    private int maxSteps;

    @Value("${agent.sql.auto-execute-on-valid:true}")
    private boolean autoExecuteOnValid;

    @Value("${agent.sql.decision-cache-max-size:512}")
    private int decisionCacheMaxSize;

    @Value("${agent.sql.lesson-recall-limit:2}")
    private int lessonRecallLimit;

    @Value("${agent.sql.max-validation-retries-per-sql:1}")
    private int maxValidationRetriesPerSql;

    @Value("${agent.sql.max-unresolved-retries:2}")
    private int maxUnresolvedRetries;

    @Value("${dashboard.routing.file-policy-enabled:true}")
    private boolean filePolicyEnabled;

    public AutonomousSqlAgentService(
            ChatClient chatClient,
            ObjectMapper objectMapper,
            AgentSqlTools tools,
            AgentMemoryStore memoryStore
    ) {
        this.chatClient = chatClient;
        this.objectMapper = objectMapper;
        this.tools = tools;
        this.memoryStore = memoryStore;
    }

    public AgentRunResult runFull(String sessionId, String connectionId, String question) {
        return runFull(sessionId, connectionId, question, AgentStepListener.NOOP);
    }

    public AgentRunResult runFull(
            String sessionId,
            String connectionId,
            String question,
            AgentStepListener listener
    ) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question required");
        }

        AgentStepListener stepListener = listener == null ? AgentStepListener.NOOP : listener;
        AgentContext context = AgentContext.start(sessionId, connectionId, question, maxSteps);
        List<String> lessons = memoryStore.recallLessons(connectionId, question, Math.max(0, lessonRecallLimit));

        ResolutionMode mode = ResolutionMode.DATABASE;
        String resolvedPath = null;
        String payloadJson = null;
        boolean lastSqlValidated = false;
        String lastObservationHash = null;
        Map<String, Integer> validationFailuresBySqlHash = new HashMap<>();
        int unresolvedFailures = 0;
        boolean forceRegenerateNext = false;

        log.info("Agent run started. sessionId={}, connectionId={}, maxSteps={}, autoExecuteOnValid={}, lessons={}",
                sessionId, connectionId, context.maxSteps(), autoExecuteOnValid, lessons.size());

        for (int step = 1; step <= context.maxSteps(); step++) {
            AgentDecision decision = nextDecision(
                    context, lessons, step, lastSqlValidated, forceRegenerateNext
            );
            forceRegenerateNext = false;

            if (decision.action() == AgentDecision.Action.ABSTAIN) {
                String reason = isBlank(decision.reason()) ? "Agent abstained from answering" : decision.reason();
                log.info("Agent abstained at step={}: {}", step, reason);
                context = emitStep(context, stepListener, new AgentStepResult(
                        step, decision.thought(), ACTION_ABSTAIN, STATUS_ERROR, null, null, reason
                ));
                memoryStore.recordEpisode(connectionId, question, null, false, reason);
                return new AgentRunResult(context, ResolutionMode.ABSTAIN, null, null);
            }

            if (decision.action() == AgentDecision.Action.FINAL_ANSWER) {
                if (isResolvedFilePath(resolvedPath) && isBlank(decision.finalSql())) {
                    log.info("Completing file discovery run at step={} with resolvedPath={}", step, resolvedPath);
                    context = emitStep(context, stepListener, new AgentStepResult(
                            step, decision.thought(), ACTION_FINAL_ANSWER, STATUS_FINAL, null, null, resolvedPath
                    ));
                    memoryStore.recordEpisode(connectionId, question, null, true, "Resolved file " + resolvedPath);
                    return new AgentRunResult(context, ResolutionMode.FILE_SEARCH, resolvedPath, "[]");
                }
                if (decision.finalSql() != null) {
                    String normalized = stripSql(decision.finalSql());
                    if (!isBlank(normalized)) {
                        String validation = (lastSqlValidated && normalized.equals(context.lastCandidateSql()))
                                ? STATUS_VALID
                                : tools.validateSqlCandidate(connectionId, question, normalized);
                        if (STATUS_VALID.equals(validation)) {
                            payloadJson = tools.executeSql(connectionId, normalized);
                            String hash = sha256(normalized);
                            context = emitStep(context, stepListener, new AgentStepResult(
                                    step, decision.thought(), ACTION_FINAL_ANSWER, STATUS_FINAL, normalized, hash, "EXECUTED"
                            ));
                            memoryStore.recordEpisode(connectionId, question, normalized, true, "Agent executed query");
                            return new AgentRunResult(context, ResolutionMode.DATABASE, null, payloadJson);
                        }
                        lastSqlValidated = false;
                        context = emitStep(context, stepListener, new AgentStepResult(
                                step, decision.thought(), ACTION_FINAL_ANSWER, STATUS_INVALID,
                                normalized, sha256(normalized), validation
                        ));
                        continue;
                    }
                }
            }

            String toolName = decision.toolName() == null ? "" : decision.toolName().trim();
            String lowerTool = toolName.toLowerCase(Locale.ROOT);
            Map<String, String> args = decision.arguments() == null ? Map.of() : decision.arguments();

            // Bypass SQL semantic gating if a file has already been resolved or is explicitly requested
            if (TOOL_GENERATE_SQL_CANDIDATE.equals(lowerTool)
                    && isFileDiscoveryBypass(question, resolvedPath)) {
                String pathForResult = isResolvedFilePath(resolvedPath)
                        ? resolvedPath
                        : args.getOrDefault("path", "");
                log.info("Bypassing SQL semantic gating at step={} for file/source discovery intent (path='{}')",
                        step, pathForResult);
                context = emitStep(context, stepListener, new AgentStepResult(
                        step, decision.thought(), ACTION_FINAL_ANSWER, STATUS_FINAL, null, null,
                        isBlank(pathForResult) ? "FILE_SEARCH" : pathForResult
                ));
                memoryStore.recordEpisode(connectionId, question, null, true, "Bypassed SQL gating for file discovery");
                return new AgentRunResult(
                        context,
                        ResolutionMode.FILE_SEARCH,
                        isBlank(pathForResult) ? null : pathForResult,
                        "[]"
                );
            }

            try {
                log.debug("Agent dispatching step={}/{}, tool={}, sessionId={}",
                        step, context.maxSteps(), toolName, sessionId);
                String observation = dispatchTool(connectionId, question, context, lowerTool, args);

                if (TOOL_RESOLVE_FILE.equals(lowerTool)) {
                    mode = ResolutionMode.FILE_SEARCH;
                    resolvedPath = observation;
                    FileRoutingPolicy.Decision policyDecision = evaluateRoutingPolicy(question, resolvedPath);
                    if (isResolvedFilePath(resolvedPath) && policyDecision.route() != FileRoutingPolicy.Route.SQL) {
                        log.info("File resolved at step={}; returning FILE_SEARCH without SQL semantic gating: {}",
                                step, resolvedPath);
                        context = emitStep(context, stepListener, new AgentStepResult(
                                step, decision.thought(), toolName, STATUS_FINAL, null, null, resolvedPath
                        ));
                        memoryStore.recordEpisode(connectionId, question, null, true, "Resolved file " + resolvedPath);
                        return new AgentRunResult(context, ResolutionMode.FILE_SEARCH, resolvedPath, "[]");
                    }
                    if (isResolvedFilePath(resolvedPath) && policyDecision.route() == FileRoutingPolicy.Route.SQL) {
                        log.warn("FileRoutingPolicy suppressed early FILE_SEARCH exit at step={} for analytical prompt (reason='{}')",
                                step, policyDecision.reason());
                        resolvedPath = null;
                        mode = ResolutionMode.DATABASE;
                    }
                } else if (TOOL_ANALYZE_FILE_PATH.equals(lowerTool)) {
                    mode = ResolutionMode.FILE_ANALYSIS;
                    resolvedPath = args.getOrDefault("path", resolvedPath);
                    payloadJson = observation;
                    context = emitStep(context, stepListener, new AgentStepResult(
                            step, decision.thought(), toolName, STATUS_FINAL, null, null, observation
                    ));
                    memoryStore.recordEpisode(connectionId, question, null, true, "Agent analyzed file " + resolvedPath);
                    return new AgentRunResult(context, mode, resolvedPath, payloadJson);
                } else if (TOOL_EXECUTE_SQL.equals(lowerTool)) {
                    String sql = stripSql(args.getOrDefault("sql", context.lastCandidateSql()));
                    payloadJson = observation;
                    context = emitStep(context, stepListener, new AgentStepResult(
                            step, decision.thought(), toolName, STATUS_FINAL, sql, sha256(sql), "EXECUTED"
                    ));
                    memoryStore.recordEpisode(connectionId, question, sql, true, "Agent executed query");
                    return new AgentRunResult(context, ResolutionMode.DATABASE, null, payloadJson);
                }

                String candidateSql = resolveCandidateSql(lowerTool, observation, args, context);
                String hash = isBlank(candidateSql) ? null : sha256(candidateSql);
                String observationHash = observation == null ? "" : sha256(observation);

                if (TOOL_GENERATE_SQL_CANDIDATE.equals(lowerTool)
                        && hash != null
                        && (context.seenSqlHashes().contains(hash) || observationHash.equals(lastObservationHash))) {
                    log.info("Agent detected duplicate SQL candidate at step={}, hash={}", step, hash);
                    context = emitStep(context, stepListener, new AgentStepResult(
                            step, decision.thought(), toolName, STATUS_INVALID, candidateSql, hash,
                            "DUPLICATE_CANDIDATE sha256=" + hash
                    ));
                    continue;
                }

                if (TOOL_GENERATE_SQL_CANDIDATE.equals(lowerTool)) {
                    lastObservationHash = observationHash;
                    unresolvedFailures = 0;
                }

                String status;
                if (TOOL_VALIDATE_SQL_CANDIDATE.equals(lowerTool)) {
                    boolean valid = STATUS_VALID.equals(observation);
                    lastSqlValidated = valid;
                    status = valid ? STATUS_VALID : STATUS_INVALID;
                    if (!valid && hash != null) {
                        int failures = validationFailuresBySqlHash.merge(hash, 1, Integer::sum);
                        if (failures >= Math.max(1, maxValidationRetriesPerSql)) {
                            forceRegenerateNext = true;
                            log.warn("Validation failed {} time(s) for sqlHash={} at step={}; forcing regeneration on next step",
                                    failures, hash, step);
                        }
                    }
                } else {
                    if (TOOL_GENERATE_SQL_CANDIDATE.equals(lowerTool)) {
                        lastSqlValidated = false;
                    }
                    status = STATUS_OBSERVED;
                }

                context = emitStep(context, stepListener, new AgentStepResult(
                        step, decision.thought(), toolName, status, candidateSql, hash, observation
                ));

                if (TOOL_VALIDATE_SQL_CANDIDATE.equals(lowerTool)
                        && lastSqlValidated
                        && autoExecuteOnValid
                        && !isBlank(candidateSql)) {
                    payloadJson = tools.executeSql(connectionId, candidateSql);
                    context = emitStep(context, stepListener, new AgentStepResult(
                            step, "Auto-executing validated query", "executeSql",
                            STATUS_FINAL, candidateSql, hash, "EXECUTED"
                    ));
                    memoryStore.recordEpisode(connectionId, question, candidateSql, true, "Auto-executed validated query");
                    return new AgentRunResult(context, ResolutionMode.DATABASE, null, payloadJson);
                }

                if ("FILE_SEARCH".equals(observation) || "NO_MATCHING_FILE".equals(observation)) {
                    FileRoutingPolicy.Decision policyDecision = evaluateRoutingPolicy(question, null);
                    if (policyDecision.route() != FileRoutingPolicy.Route.SQL) {
                        context = emitStep(context, stepListener, new AgentStepResult(
                                step, "File search complete", ACTION_FINAL_ANSWER, STATUS_FINAL, null, null, observation
                        ));
                        return new AgentRunResult(context, ResolutionMode.FILE_SEARCH, null, "[]");
                    }
                    log.warn("FileRoutingPolicy ignored '{}' observation for analytical prompt (reason='{}')",
                            observation, policyDecision.reason());
                }
            } catch (RuntimeException ex) {
                lastSqlValidated = false;
                String msg = ex.getMessage() == null ? "" : ex.getMessage();
                String failedSql = context.lastCandidateSql();
                String failedHash = isBlank(failedSql) ? null : sha256(failedSql);

                if (TOOL_GENERATE_SQL_CANDIDATE.equals(lowerTool)
                        && msg.toUpperCase(Locale.ROOT).contains("UNRESOLVED")) {
                    unresolvedFailures++;
                    log.warn("SQL candidate generation returned UNRESOLVED ({}/{}) at step={}",
                            unresolvedFailures, Math.max(1, maxUnresolvedRetries), step);
                    context = emitStep(context, stepListener, new AgentStepResult(
                            step, decision.thought(), toolName, STATUS_ERROR,
                            failedSql, failedHash, msg
                    ));
                    if (unresolvedFailures >= Math.max(1, maxUnresolvedRetries)) {
                        memoryStore.recordEpisode(connectionId, question, failedSql, false, msg);
                        return new AgentRunResult(context, ResolutionMode.ABSTAIN, null, null);
                    }
                    continue;
                }

                if (TOOL_VALIDATE_SQL_CANDIDATE.equals(lowerTool) && failedHash != null) {
                    int failures = validationFailuresBySqlHash.merge(failedHash, 1, Integer::sum);
                    if (failures >= Math.max(1, maxValidationRetriesPerSql)) {
                        forceRegenerateNext = true;
                        log.warn("Tool '{}' threw {} time(s) for sqlHash={} at step={}; forcing regeneration with diagnostic: {}",
                                toolName, failures, failedHash, step, ex.getMessage());
                    }
                }
                log.warn("Agent tool '{}' failed at step={}: {}", toolName, step, ex.getMessage());
                context = emitStep(context, stepListener, new AgentStepResult(
                        step, decision.thought(), toolName, STATUS_ERROR,
                        failedSql, failedHash, ex.getMessage()
                ));
            }
        }

        String lastErr = nullToEmpty(context.lastValidationError());
        memoryStore.recordEpisode(connectionId, question, context.lastCandidateSql(), false, lastErr);
        String prefix = isNonRecoverableFailure(lastErr) ? "[NON_RECOVERABLE] " : "";
        throw new IllegalStateException(
                prefix + "Agent exhausted steps without completing request. Last error: " + lastErr
        );
    }

    public AgentContext run(String sessionId, String connectionId, String question) {
        return runFull(sessionId, connectionId, question).context();
    }

    private FileRoutingPolicy.Decision evaluateRoutingPolicy(String question, String resolvedPath) {
        if (!filePolicyEnabled) {
            return new FileRoutingPolicy.Decision(FileRoutingPolicy.Route.FILE_SEARCH, "File policy disabled");
        }
        List<String> paths = isResolvedFilePath(resolvedPath) ? List.of(resolvedPath) : List.of();
        return FileRoutingPolicy.evaluate(question, paths);
    }

    private boolean isNonRecoverableFailure(String error) {
        if (isBlank(error)) {
            return false;
        }
        String lower = error.toLowerCase(Locale.ROOT);
        return lower.contains("unverified join predicate")
                || lower.contains("unknown column reference")
                || lower.contains("not authorized by analytical plan")
                || lower.contains("exhausted steps");
    }

    private boolean isResolvedFilePath(String path) {
        if (isBlank(path)) {
            return false;
        }
        String trimmed = path.trim();
        return !"FILE_SEARCH".equalsIgnoreCase(trimmed)
                && !"NO_MATCHING_FILE".equalsIgnoreCase(trimmed)
                && !"NONE".equalsIgnoreCase(trimmed);
    }

    private boolean isFileDiscoveryBypass(String question, String resolvedPath) {
        if (isResolvedFilePath(resolvedPath)) {
            return filePolicyEnabled
                    ? FileRoutingPolicy.evaluate(question, List.of(resolvedPath)).route() != FileRoutingPolicy.Route.SQL
                    : true;
        }
        if (isBlank(question)) {
            return false;
        }
        if (filePolicyEnabled) {
            FileRoutingPolicy.Decision decision = FileRoutingPolicy.evaluate(question, List.of());
            return decision.route() != FileRoutingPolicy.Route.SQL;
        }
        return false;
    }

    private AgentContext emitStep(AgentContext context, AgentStepListener listener, AgentStepResult stepResult) {
        AgentContext updated = context.appendStep(stepResult);
        try {
            listener.onStep(stepResult);
        } catch (RuntimeException ex) {
            log.warn("Agent step listener failed for step={}: {}", stepResult.step(), ex.getMessage());
        }
        return updated;
    }

    private AgentDecision nextDecision(
            AgentContext context,
            List<String> lessons,
            int step,
            boolean lastSqlValidated,
            boolean forceRegenerateNext
    ) {
        String lastSql = context.lastCandidateSql();
        if (forceRegenerateNext) {
            String diag = nullToEmpty(context.lastValidationError());
            log.info("Bypassing fast-path at step={} to regenerate SQL with diagnostic='{}'",
                    step, truncate(diag, 200));
            return new AgentDecision(
                    AgentDecision.Action.CALL_TOOL,
                    "Regenerating SQL candidate after repeated validation failure",
                    "generateSqlCandidate",
                    Map.of("diagnostic", diag, "sql", nullToEmpty(lastSql)),
                    null,
                    diag
            );
        }
        if (!isBlank(lastSql) && !lastSqlValidated) {
            log.debug("Fast-path validation at step={} for lastCandidateSql", step);
            return new AgentDecision(
                    AgentDecision.Action.CALL_TOOL,
                    "Fast-path validation of latest candidate",
                    "validateSqlCandidate",
                    Map.of("sql", lastSql),
                    lastSql,
                    null
            );
        }
        if (lastSqlValidated && !isBlank(lastSql)) {
            log.debug("Fast-path execution at step={} for validated candidate", step);
            return new AgentDecision(
                    AgentDecision.Action.CALL_TOOL,
                    "Fast-path execution of validated candidate",
                    "executeSql",
                    Map.of("sql", lastSql),
                    lastSql,
                    null
            );
        }
        return decideNextAction(context, lessons, step);
    }

    private String resolveCandidateSql(
            String lowerTool,
            String observation,
            Map<String, String> args,
            AgentContext context
    ) {
        return switch (lowerTool) {
            case TOOL_GENERATE_SQL_CANDIDATE -> stripSql(observation);
            case TOOL_VALIDATE_SQL_CANDIDATE -> stripSql(args.getOrDefault("sql", context.lastCandidateSql()));
            default -> context.lastCandidateSql();
        };
    }

    private AgentDecision decideNextAction(AgentContext context, List<String> lessons, int step) {
        String historyText = context.history().stream()
                .map(h -> "step=" + h.step() + " tool=" + h.toolName() + " status=" + h.status()
                        + " obs=" + truncate(h.observation(), 200))
                .reduce((a, b) -> a + "\n" + b)
                .orElse("NONE");

        String cacheKey = sha256(
                context.connectionId() + "|" + context.question() + "|" + step + "|"
                        + nullToEmpty(context.lastCandidateSql()) + "|"
                        + nullToEmpty(context.lastValidationError()) + "|" + historyText
        );
        AgentDecision cached = decisionCache.get(cacheKey);
        if (cached != null) {
            log.debug("Decision cache hit at step={}", step);
            return cached;
        }

        String sys = """
                You are an autonomous analytics agent. Minimize steps.
                On step 1 for structured query requests, generate a candidate directly unless files are explicitly requested.
                Return ONLY JSON matching:
                {"action":"CALL_TOOL","thought":"...","toolName":"...","arguments":{"diagnostic":"...","sql":"...","path":"..."},"finalSql":"...","reason":"..."}
                The "action" field MUST be EXACTLY one of: CALL_TOOL, FINAL_ANSWER, ABSTAIN.
                Never include a pipe character (|) inside "action".
                Available tools: discoverSources, resolveFile, analyzeFilePath, inspectSchema, resolveSemantics, buildCteSkeleton, generateSqlCandidate, validateSqlCandidate, executeSql.
                No markdown fences.
                """;

        String user = "step=" + step + "/" + context.maxSteps()
                + "\nconnectionId=" + context.connectionId()
                + "\nquestion=" + context.question()
                + "\nlessons=" + lessons
                + "\nlastCandidateSql=" + truncate(context.lastCandidateSql(), 500)
                + "\nlastValidationError=" + truncate(context.lastValidationError(), 250)
                + "\nhistory:\n" + historyText;

        String raw = null;
        try {
            raw = chatClient.prompt().system(sys).user(user).call().content();
            log.debug("Agent step={} raw decision: {}", step, truncate(raw, 1000));
            String clean = extractJsonObject(raw);

            JsonNode root = parseDecisionJson(clean);
            AgentDecision.Action action = parseAction(root.path("action").asText(""));
            String toolName = readNullableText(root, "toolName", "");
            String thought = readNullableText(root, "thought", "");
            String finalSql = readNullableText(root, "finalSql", null);
            String reason = readNullableText(root, "reason", null);

            Map<String, String> args = new HashMap<>();
            JsonNode argsNode = root.path("arguments");
            if (argsNode.isObject()) {
                argsNode.fields().forEachRemaining(entry -> {
                    if (entry.getValue() != null && !entry.getValue().isNull()) {
                        args.put(entry.getKey(), entry.getValue().asText());
                    }
                });
            }

            AgentDecision parsed = new AgentDecision(action, thought, toolName, args, finalSql, reason);
            cacheDecision(cacheKey, parsed);
            return parsed;
        } catch (Exception ex) {
            log.warn("Agent step={} decision parse failed (raw='{}'): {}", step, truncate(raw, 400), ex.getMessage());
            if (step >= context.maxSteps()) {
                return new AgentDecision(
                        AgentDecision.Action.ABSTAIN,
                        "Decision parse failed on final step",
                        null,
                        Map.of(),
                        null,
                        "Decision parse error: " + ex.getMessage()
                );
            }
            String nextTool = isBlank(context.lastCandidateSql()) ? "generateSqlCandidate" : "validateSqlCandidate";
            String diag = nullToEmpty(context.lastValidationError());
            return new AgentDecision(
                    AgentDecision.Action.CALL_TOOL,
                    "Recovering from decision JSON parse failure",
                    nextTool,
                    Map.of("diagnostic", diag, "sql", nullToEmpty(context.lastCandidateSql())),
                    null,
                    ex.getMessage()
            );
        }
    }

    private JsonNode parseDecisionJson(String clean) throws Exception {
        try {
            return objectMapper.readTree(clean);
        } catch (Exception firstFailure) {
            String repaired = STRAY_ESCAPED_QUOTE_BEFORE_KEY.matcher(clean).replaceAll("\"$1");
            return objectMapper.readTree(repaired);
        }
    }

    private String dispatchTool(
            String connectionId,
            String question,
            AgentContext context,
            String lowerTool,
            Map<String, String> args
    ) {
        return switch (lowerTool) {
            case TOOL_DISCOVER_SOURCES -> tools.discoverSources(question);
            case TOOL_RESOLVE_FILE -> tools.resolveFile(question);
            case TOOL_ANALYZE_FILE_PATH -> tools.analyzeFilePath(args.getOrDefault("path", ""));
            case TOOL_INSPECT_SCHEMA -> tools.inspectSchema(connectionId);
            case TOOL_RESOLVE_SEMANTICS -> tools.resolveSemantics(connectionId, question);
            case TOOL_BUILD_CTE_SKELETON -> tools.buildCteSkeleton(connectionId, question);
            case TOOL_VALIDATE_SQL_CANDIDATE -> tools.validateSqlCandidate(
                    connectionId, question, stripSql(args.getOrDefault("sql", context.lastCandidateSql()))
            );
            case TOOL_EXECUTE_SQL -> tools.executeSql(
                    connectionId, stripSql(args.getOrDefault("sql", context.lastCandidateSql()))
            );
            default -> tools.generateSqlCandidate(
                    connectionId, question, args.getOrDefault("diagnostic", context.lastValidationError())
            );
        };
    }

    private AgentDecision.Action parseAction(String rawAction) {
        String normalized = rawAction == null ? "" : rawAction.trim().toUpperCase(Locale.ROOT);
        int pipeIdx = normalized.indexOf('|');
        if (pipeIdx >= 0) {
            normalized = normalized.substring(0, pipeIdx).trim();
        }
        return switch (normalized) {
            case ACTION_FINAL_ANSWER -> AgentDecision.Action.FINAL_ANSWER;
            case ACTION_ABSTAIN -> AgentDecision.Action.ABSTAIN;
            default -> AgentDecision.Action.CALL_TOOL;
        };
    }

    private String extractJsonObject(String raw) {
        if (raw == null) {
            return "";
        }
        String clean = raw.strip()
                .replaceFirst("(?is)^```(?:json)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .trim();
        int start = clean.indexOf('{');
        int end = clean.lastIndexOf('}');
        return (start >= 0 && end > start) ? clean.substring(start, end + 1) : clean;
    }

    private String readNullableText(JsonNode root, String field, String defaultValue) {
        JsonNode node = root.path(field);
        return (node.isMissingNode() || node.isNull()) ? defaultValue : node.asText();
    }

    private void cacheDecision(String key, AgentDecision parsed) {
        int cap = Math.max(16, decisionCacheMaxSize);
        if (decisionCache.size() >= cap) {
            decisionCache.clear();
        }
        decisionCache.put(key, parsed);
    }

    private String stripSql(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.strip()
                .replaceFirst("(?is)^```(?:sql)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .trim();
        return cleaned.endsWith(";") ? cleaned.substring(0, cleaned.length() - 1).trim() : cleaned;
    }

    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}