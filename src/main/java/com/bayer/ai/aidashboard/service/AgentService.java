package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.Exception.AnalyticalClarificationException;
import com.bayer.ai.aidashboard.adaptive.SqlLearningRepository;
import com.bayer.ai.aidashboard.agent.AutonomousSqlAgentService;
import com.bayer.ai.aidashboard.agent.AutonomousSqlAgentService.AgentRunResult;
import com.bayer.ai.aidashboard.agent.AutonomousSqlAgentService.ResolutionMode;
import com.bayer.ai.aidashboard.agent.FileRoutingPolicy;
import com.bayer.ai.aidashboard.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class AgentService {

    private final QueryIntentService queryIntentService;
    private final AutonomousSqlAgentService autonomousSqlAgentService;
    private final VisualizationDecisionEngine visualizationDecisionEngine;
    private final InsightGeneratorService insightGeneratorService;
    private final KpiGeneratorService kpiGeneratorService;
    private final LocalFileConnector localFileConnector;
    private final LayoutAgentService layoutAgentService;
    private final DashboardSummaryBuilder summaryBuilder;
    private final DashboardDataAssembler dataAssembler;
    private final SqlLearningRepository sqlLearningRepository;
    private final ObjectMapper objectMapper;

    @Value("${dashboard.adaptive.default-connection:default}")
    private String defaultConnectionId;

    @Value("${dashboard.temporal.display-zone:}")
    private String displayZoneOverride;

    @Value("${dashboard.routing.file-policy-enabled:true}")
    private boolean filePolicyEnabled;

    private static final Map<String, String> EXTENSION_ALIASES = Map.ofEntries(
            Map.entry("xls", "EXCEL"),
            Map.entry("xlsx", "EXCEL"),
            Map.entry("xlsm", "EXCEL"),
            Map.entry("xlsb", "EXCEL"),
            Map.entry("htm", "HTML"),
            Map.entry("jpeg", "JPG"),
            Map.entry("yml", "YAML")
    );

    public DashboardResponse analyze(String prompt) {
        long startNs = System.nanoTime();
        try {
            if (prompt == null || prompt.isBlank()) {
                return message(prompt, "Question is empty", "ERROR");
            }

            FileRoutingPolicy.Decision preRoute = evaluateFilePolicy(prompt, Collections.emptyList());
            if (filePolicyEnabled && preRoute.route() == FileRoutingPolicy.Route.SQL) {
                log.debug("FileRoutingPolicy steered prompt to SQL pipeline: reason='{}'", preRoute.reason());
            }

            AgentRunResult runResult = autonomousSqlAgentService.runFull(
                    UUID.randomUUID().toString(),
                    defaultConnectionId,
                    prompt
            );

            return buildDashboard(prompt, runResult, startNs);
        } catch (AnalyticalClarificationException ex) {
            return message(prompt, ex.getMessage(), "CLARIFICATION");
        } catch (Exception ex) {
            return handleAnalysisException(prompt, startNs, ex);
        }
    }

    public DashboardResponse buildDashboard(String prompt, AgentRunResult runResult) {
        long startNs = System.nanoTime();
        try {
            if (prompt == null || prompt.isBlank()) {
                return message(prompt, "Question is empty", "ERROR");
            }
            if (runResult == null) {
                return message(prompt, "Agent run result is missing", "ERROR");
            }
            return buildDashboard(prompt, runResult, startNs);
        } catch (AnalyticalClarificationException ex) {
            return message(prompt, ex.getMessage(), "CLARIFICATION");
        } catch (Exception ex) {
            return handleAnalysisException(prompt, startNs, ex);
        }
    }

    private DashboardResponse buildDashboard(String prompt, AgentRunResult runResult, long startNs) {
        QueryIntent intent = queryIntentService.detect(prompt);

        if (runResult.mode() == ResolutionMode.ABSTAIN) {
            String reason = runResult.context().history().isEmpty()
                    ? "Agent abstained from answering"
                    : Objects.toString(
                    runResult.context().history().get(runResult.context().history().size() - 1).observation(),
                    "Agent abstained from answering"
            );
            return message(prompt, reason, "CLARIFICATION");
        }

        if (runResult.mode() == ResolutionMode.FILE_SEARCH) {
            List<String> candidatePaths = extractCandidatePaths(runResult.resolvedPath());
            FileRoutingPolicy.Decision fileDecision = evaluateFilePolicy(prompt, candidatePaths);
            if (filePolicyEnabled && fileDecision.route() == FileRoutingPolicy.Route.SQL) {
                log.warn("FileRoutingPolicy flagged FILE_SEARCH for analytical prompt='{}' (reason='{}'); checking SQL fallback",
                        prompt, fileDecision.reason());
                String fallbackSql = runResult.context() == null ? null : runResult.context().finalSql();
                if (fallbackSql != null && !fallbackSql.isBlank()) {
                    List rows = normalizeTemporalRows(parseRows(runResult.rawPayloadJson()));
                    markExecutedApprovedSafely(prompt, fallbackSql, rows);
                    return dashboard(prompt, intent, rows, fallbackSql);
                }
                // Do not hard-fail with ERROR when no SQL payload exists; allow fileSearchFromPaths
                // to return the result while recording the policy warning in logs.
            }
            return fileSearchFromPaths(prompt, runResult.resolvedPath());
        }

        List rows = normalizeTemporalRows(parseRows(runResult.rawPayloadJson()));
        if (runResult.mode() == ResolutionMode.FILE_ANALYSIS) {
            String sourceLabel = "LOCAL_FILE : " + Objects.toString(runResult.resolvedPath(), "unknown");
            return dashboard(prompt, intent, rows, sourceLabel);
        }

        String sql = runResult.context().finalSql();
        markExecutedApprovedSafely(prompt, sql, rows);
        DashboardResponse response = dashboard(prompt, intent, rows, sql);
        log.info("Agent analysis completed. steps={}, totalMs={}, records={}",
                runResult.context().history().size(), elapsedMs(startNs), response.getRecordCount());
        return response;
    }

    private FileRoutingPolicy.Decision evaluateFilePolicy(String prompt, List<String> matchedFiles) {
        if (!filePolicyEnabled) {
            return new FileRoutingPolicy.Decision(FileRoutingPolicy.Route.SQL, "File policy disabled");
        }
        return FileRoutingPolicy.evaluate(prompt, matchedFiles);
    }

    private List<String> extractCandidatePaths(String rawPaths) {
        if (rawPaths == null || rawPaths.isBlank() || rawPaths.startsWith("NO_")) {
            return Collections.emptyList();
        }
        return Arrays.stream(rawPaths.split("\\R"))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .toList();
    }

    private List normalizeTemporalRows(List rawRows) {
        if (rawRows == null || rawRows.isEmpty()) {
            return Collections.emptyList();
        }
        ZoneId zone = resolveDisplayZone();
        List<Object> normalized = new ArrayList<>(rawRows.size());
        for (Object item : rawRows) {
            if (!(item instanceof Map<?, ?> rowMap)) {
                normalized.add(item);
                continue;
            }
            Map<Object, Object> copy = new LinkedHashMap<>(rowMap.size());
            for (Map.Entry<?, ?> entry : rowMap.entrySet()) {
                copy.put(entry.getKey(), normalizeTemporalValue(entry.getValue(), zone));
            }
            normalized.add(copy);
        }
        return normalized;
    }

    private Object normalizeTemporalValue(Object value, ZoneId zone) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp ts) {
            ZonedDateTime zdt = ts.toInstant().atZone(zone);
            return isBucketMidnight(zdt) ? zdt.toLocalDate().toString() : value;
        }
        if (value instanceof Instant instant) {
            ZonedDateTime zdt = instant.atZone(zone);
            return isBucketMidnight(zdt) ? zdt.toLocalDate().toString() : value;
        }
        if (value instanceof OffsetDateTime odt) {
            ZonedDateTime zdt = odt.atZoneSameInstant(zone);
            return isBucketMidnight(zdt) ? zdt.toLocalDate().toString() : value;
        }
        if (value instanceof ZonedDateTime zdt) {
            ZonedDateTime converted = zdt.withZoneSameInstant(zone);
            return isBucketMidnight(converted) ? converted.toLocalDate().toString() : value;
        }
        if (value instanceof String str) {
            String trimmed = str.trim();
            if (trimmed.matches("^\\d{4}-\\d{2}-\\d{2}T.*(?:Z|[+-]\\d{2}:?\\d{2})$")) {
                try {
                    ZonedDateTime zdt = OffsetDateTime.parse(trimmed).atZoneSameInstant(zone);
                    if (isBucketMidnight(zdt)) {
                        return zdt.toLocalDate().toString();
                    }
                } catch (DateTimeParseException ignored) {
                    try {
                        ZonedDateTime zdt = Instant.parse(trimmed).atZone(zone);
                        if (isBucketMidnight(zdt)) {
                            return zdt.toLocalDate().toString();
                        }
                    } catch (DateTimeParseException ignoredAgain) {
                        return value;
                    }
                }
            }
        }
        return value;
    }

    private boolean isBucketMidnight(ZonedDateTime zdt) {
        LocalTime t = zdt.toLocalTime();
        return t.equals(LocalTime.MIDNIGHT);
    }

    private ZoneId resolveDisplayZone() {
        if (displayZoneOverride != null && !displayZoneOverride.isBlank()) {
            try {
                return ZoneId.of(displayZoneOverride.trim());
            } catch (Exception ex) {
                log.debug("Invalid dashboard.temporal.display-zone='{}', falling back to system default", displayZoneOverride);
            }
        }
        return ZoneId.systemDefault();
    }

    private DashboardResponse handleAnalysisException(String prompt, long startNs, Exception ex) {
        String sqlState = findSqlState(ex);
        log.error("Agent analysis failed for prompt='{}' after {} ms [SQLSTATE={}]: {}",
                prompt, elapsedMs(startNs), sqlState == null ? "N/A" : sqlState, ex.getMessage(), ex);
        String baseDetail = (ex.getMessage() == null || ex.getMessage().isBlank())
                ? ex.getClass().getSimpleName()
                : ex.getMessage();
        String detail = sqlState == null ? baseDetail : "[SQLSTATE=" + sqlState + "] " + baseDetail;
        return message(prompt, detail, "ERROR");
    }

    private List parseRows(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, List.class);
        } catch (Exception ex) {
            return Collections.emptyList();
        }
    }

    private DashboardResponse fileSearchFromPaths(String prompt, String rawPaths) {
        if (rawPaths == null || rawPaths.isBlank() || rawPaths.startsWith("NO_")) {
            return message(prompt, "No matching file found", "FILE");
        }
        List<FileWidgetItem> files = Arrays.stream(rawPaths.split("\\R"))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .map(Path::of)
                .flatMap(p -> localFileConnector.searchByExactFileName(p.getFileName().toString()).stream())
                .map(this::fileItem)
                .toList();

        Widget widget = new Widget();
        widget.setType("file");
        widget.setTitle("Available Files");
        widget.setFiles(files);

        return DashboardResponse.builder()
                .prompt(prompt)
                .sql("LOCAL_FILE_SEARCH")
                .chartType("FILE")
                .recordCount(files.size())
                .records(Collections.emptyList())
                .insights(List.of(files.size() + " matching file(s) found"))
                .kpis(Collections.emptyMap())
                .files(files)
                .widget(widget)
                .widgets(List.of(widget))
                .layout(null)
                .datasets(Collections.emptyMap())
                .build();
    }

    private String findSqlState(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
        }
        return null;
    }

    private void markExecutedApprovedSafely(String prompt, String sql, List data) {
        if (sqlLearningRepository == null) {
            return;
        }
        int rowCount = data == null ? 0 : data.size();
        if (!passesApprovalSanityCheck(prompt, sql, data)) {
            log.warn("Skipping APPROVED promotion due to post-execution sanity check. rows={}, prompt='{}'",
                    rowCount, prompt);
            return;
        }
        try {
            sqlLearningRepository.markExecutedApproved(prompt, sql);
        } catch (RuntimeException ex) {
            log.warn("Could not mark executed SQL as APPROVED: {}", ex.getMessage());
        }
    }

    private boolean passesApprovalSanityCheck(String prompt, String sql, List data) {
        if (sql == null || sql.isBlank() || data == null || data.isEmpty()) {
            return false;
        }
        String lowerPrompt = prompt == null ? "" : prompt.toLowerCase(Locale.ROOT);
        String lowerSql = sql.toLowerCase(Locale.ROOT);
        for (Object item : data) {
            if (!(item instanceof Map row)) continue;
            for (Object val : row.values()) {
                if (val instanceof Double d && (d.isNaN() || d.isInfinite())) return false;
                if (val instanceof Float f && (f.isNaN() || f.isInfinite())) return false;
            }
        }
        boolean looksLikeShareOrPct = lowerPrompt.contains("contribution") || lowerPrompt.contains("share")
                || lowerPrompt.contains("percentage") || lowerPrompt.contains("percent")
                || lowerSql.contains("contribution") || lowerSql.contains("share")
                || lowerSql.contains("pct") || lowerSql.contains("percentage");
        if (looksLikeShareOrPct && data.size() > 1) {
            Set<String> candidateCols = new LinkedHashSet<>();
            for (Object item : data) {
                if (!(item instanceof Map row)) continue;
                for (Object keyObj : row.keySet()) {
                    String col = String.valueOf(keyObj).toLowerCase(Locale.ROOT);
                    if (col.contains("pct") || col.contains("percent") || col.contains("share") || col.contains("contribution")) {
                        candidateCols.add(String.valueOf(keyObj));
                    }
                }
            }
            for (String col : candidateCols) {
                int nonNullCount = 0;
                int allHundredCount = 0;
                for (Object item : data) {
                    if (!(item instanceof Map row)) continue;
                    Object raw = row.get(col);
                    if (raw == null) continue;
                    BigDecimal bd = toBigDecimalOrNull(raw);
                    if (bd == null) continue;
                    nonNullCount++;
                    if (bd.compareTo(BigDecimal.valueOf(100)) == 0 || bd.compareTo(BigDecimal.valueOf(100.0)) == 0) {
                        allHundredCount++;
                    }
                }
                if (nonNullCount > 1 && allHundredCount == nonNullCount) {
                    return false;
                }
            }
        }
        return true;
    }

    private BigDecimal toBigDecimalOrNull(Object value) {
        if (value instanceof BigDecimal bd) return bd;
        if (value instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private DashboardResponse dashboard(String prompt, QueryIntent intent, List data, String sql) {
        List safeData = data == null ? Collections.emptyList() : data;
        if (safeData.isEmpty()) {
            String emptyMsg = "No matching records were found for the current filters or date range.";
            return DashboardResponse.builder()
                    .prompt(prompt)
                    .sql(sql)
                    .chartType("MESSAGE")
                    .intent(intent)
                    .recordCount(0)
                    .records(Collections.emptyList())
                    .insights(List.of(emptyMsg))
                    .kpis(Collections.emptyMap())
                    .layout(null)
                    .datasets(Collections.emptyMap())
                    .widget(null)
                    .widgets(Collections.emptyList())
                    .build();
        }

        DashboardDecision decision = visualizationDecisionEngine.decide(prompt, safeData);
        Map kpis = kpiGeneratorService.generate(decision, safeData);
        List insights = insightGeneratorService.generateInsights(decision, safeData);
        DashboardSummary summary = sql.startsWith("LOCAL_FILE")
                ? summaryBuilder.build(intent, safeData)
                : summaryBuilder.build(intent, safeData, sql);
        DashboardLayout layout = layoutAgentService.generateLayout(prompt, summary);
        Map datasets = dataAssembler.buildDatasets(prompt, safeData, kpis);

        String resolvedChartType = decision.getChartType().name();
        Object assembledChartType = datasets.get("chartType");
        if (assembledChartType instanceof String s && !s.isBlank()) {
            resolvedChartType = s;
        }

        return DashboardResponse.builder()
                .prompt(prompt)
                .sql(sql)
                .chartType(resolvedChartType)
                .intent(intent)
                .recordCount(safeData.size())
                .records(safeData)
                .insights(insights)
                .kpis(kpis)
                .layout(layout)
                .datasets(datasets)
                .widget(null)
                .widgets(Collections.emptyList())
                .build();
    }

    private FileWidgetItem fileItem(Path p) {
        Path fileNamePath = p == null ? null : p.getFileName();
        String fileName = fileNamePath == null ? "unknown" : fileNamePath.toString();
        String type = detectFileType(fileName);

        long sizeBytes = 0L;
        if (p != null) {
            try {
                sizeBytes = Files.size(p);
            } catch (Exception ex) {
                sizeBytes = p.toFile().length();
            }
        }

        String encodedPath = URLEncoder.encode(
                p == null ? "" : p.toString(),
                StandardCharsets.UTF_8
        );

        return new FileWidgetItem(
                fileName,
                "/api/files/download?path=" + encodedPath,
                sizeBytes,
                type
        );
    }

    private String detectFileType(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "FILE";
        }
        int dotIdx = fileName.lastIndexOf('.');
        if (dotIdx < 0 || dotIdx == fileName.length() - 1) {
            return "FILE";
        }
        String ext = fileName.substring(dotIdx + 1).toLowerCase(Locale.ROOT);
        return EXTENSION_ALIASES.getOrDefault(ext, ext.toUpperCase(Locale.ROOT));
    }

    private DashboardResponse message(String prompt, String text, String type) {
        return DashboardResponse.builder()
                .prompt(prompt)
                .sql(null)
                .chartType(type)
                .intent(QueryIntent.UNKNOWN)
                .recordCount(0)
                .records(Collections.emptyList())
                .insights(List.of(text == null ? "Unknown error" : text))
                .kpis(Collections.emptyMap())
                .widget(null)
                .widgets(Collections.emptyList())
                .layout(null)
                .datasets(Collections.emptyMap())
                .build();
    }

    private long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}