package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.Exception.AnalyticalClarificationException;
import com.bayer.ai.aidashboard.adaptive.SqlLearningRepository;
import com.bayer.ai.aidashboard.model.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class AgentService {
    private static final long DISCOVERY_CACHE_TTL_SEC = 120L;
    private static final Pattern FILE_INTENT_PATTERN = Pattern.compile(
            "(?i)\\b(file|files|download|csv|xlsx|xls|pdf|parquet|sheet|workbook|export|attachment)\\b"
    );

    private record DiscoveryCacheEntry(List<DiscoveryResult> results, long expiresAtSec) {}

    private final QueryIntentService queryIntentService;
    private final SourceDiscoveryService sourceDiscoveryService;
    private final SqlAgentService sqlAgentService;
    private final FileAnalyticsAdapter fileAnalyticsAdapter;
    private final VisualizationDecisionEngine visualizationDecisionEngine;
    private final InsightGeneratorService insightGeneratorService;
    private final KpiGeneratorService kpiGeneratorService;
    private final LocalFileConnector localFileConnector;
    private final JdbcTemplate jdbcTemplate;
    private final FileResolutionService fileResolutionService;
    private final LayoutAgentService layoutAgentService;
    private final DashboardSummaryBuilder summaryBuilder;
    private final DashboardDataAssembler dataAssembler;
    private final SqlLearningRepository sqlLearningRepository;

    private final Map<String, DiscoveryCacheEntry> discoveryCache = new ConcurrentHashMap<>();

    public DashboardResponse analyze(String prompt) {
        long startNs = System.nanoTime();
        try {
            if (prompt == null || prompt.isBlank()) {
                return message(prompt, "Question is empty", "ERROR");
            }
            QueryIntent intent = queryIntentService.detect(prompt);
            long discStart = System.nanoTime();
            List<DiscoveryResult> sources = discoverCached(prompt);
            long discMs = elapsedMs(discStart);

            boolean hasFileDiscoveryMatch = sources.stream()
                    .anyMatch(x -> "FILE".equalsIgnoreCase(x.getSource()));

            if (sourceDiscoveryService.isExplicitFileRequest(prompt)
                    || FILE_INTENT_PATTERN.matcher(prompt).find()
                    || hasFileDiscoveryMatch) {
                String p = prompt.toLowerCase(Locale.ROOT);
                if (p.contains("analyze") || p.contains("analyse") || p.contains("profile") || p.contains("summarize")) {
                    DiscoveryResult file = sources.stream()
                            .filter(x -> "FILE".equalsIgnoreCase(x.getSource()))
                            .findFirst()
                            .orElse(null);
                    if (file == null || file.getPath() == null) {
                        return message(prompt, "No matching file", "ERROR");
                    }
                    return analyzeFile(prompt, intent, file);
                }
                DashboardResponse fileResp = fileSearch(prompt);
                log.info("File search completed. discoveryMs={}, totalMs={}, files={}",
                        discMs, elapsedMs(startNs), fileResp.getRecordCount());
                return fileResp;
            }
            DashboardResponse response = database(prompt, intent);
            log.info("Analysis completed. discoveryMs={}, totalMs={}, records={}",
                    discMs, elapsedMs(startNs), response.getRecordCount());
            return response;
        } catch (AnalyticalClarificationException ex) {
            return message(prompt, ex.getMessage(), "CLARIFICATION");
        } catch (Exception ex) {
            String sqlState = findSqlState(ex);
            log.error("Analysis failed for prompt='{}' after {} ms [SQLSTATE={}]: {}",
                    prompt, elapsedMs(startNs), sqlState == null ? "N/A" : sqlState, ex.getMessage(), ex);
            String baseDetail = (ex.getMessage() == null || ex.getMessage().isBlank())
                    ? ex.getClass().getSimpleName()
                    : ex.getMessage();
            String detail = sqlState == null ? baseDetail : "[SQLSTATE=" + sqlState + "] " + baseDetail;
            return message(prompt, detail, "ERROR");
        }
    }

    private List<DiscoveryResult> discoverCached(String prompt) {
        String key = prompt.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        long now = Instant.now().getEpochSecond();
        DiscoveryCacheEntry entry = discoveryCache.get(key);
        if (entry != null && now < entry.expiresAtSec()) {
            return entry.results();
        }
        List<DiscoveryResult> discovered = sourceDiscoveryService.discover(prompt);
        discoveryCache.put(key, new DiscoveryCacheEntry(discovered, now + DISCOVERY_CACHE_TTL_SEC));
        return discovered;
    }

    private DashboardResponse database(String prompt, QueryIntent intent) {
        String sql;
        long sqlStart = System.nanoTime();
        try {
            sql = sqlAgentService.generateSql(prompt);
        } catch (RuntimeException ex) {
            AnalyticalClarificationException clarification = findClarification(ex);
            if (clarification != null) {
                throw clarification;
            }
            if (ex.getMessage() != null && ex.getMessage().startsWith("Unresolved analytical requirements:")) {
                throw new AnalyticalClarificationException(ex.getMessage());
            }
            throw ex;
        }
        long sqlMs = elapsedMs(sqlStart);

        if (sql == null || sql.isBlank()) {
            throw new IllegalStateException("Generated SQL query is empty");
        }

        long queryStart = System.nanoTime();
        var data = jdbcTemplate.queryForList(sql);
        long queryMs = elapsedMs(queryStart);
        log.info("SQL pipeline timings. sqlGenMs={}, jdbcMs={}, rows={}",
                sqlMs, queryMs, data == null ? 0 : data.size());

        markExecutedApprovedSafely(prompt, sql, data);
        return dashboard(prompt, intent, data, sql);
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
            log.debug("Promoted executed SQL to APPROVED. rows={}, prompt='{}'", rowCount, prompt);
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
            if (!(item instanceof Map row)) {
                continue;
            }
            for (Object val : row.values()) {
                if (val instanceof Double d && (d.isNaN() || d.isInfinite())) {
                    return false;
                }
                if (val instanceof Float f && (f.isNaN() || f.isInfinite())) {
                    return false;
                }
            }
        }

        boolean looksLikeShareOrPct = lowerPrompt.contains("contribution")
                || lowerPrompt.contains("share")
                || lowerPrompt.contains("percentage")
                || lowerPrompt.contains("percent")
                || lowerSql.contains("contribution")
                || lowerSql.contains("share")
                || lowerSql.contains("pct")
                || lowerSql.contains("percentage");

        if (looksLikeShareOrPct && data.size() > 1) {
            Set<String> candidateCols = new LinkedHashSet<>();
            for (Object item : data) {
                if (!(item instanceof Map row)) {
                    continue;
                }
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
                    if (!(item instanceof Map row)) {
                        continue;
                    }
                    Object raw = row.get(col);
                    if (raw == null) {
                        continue;
                    }
                    BigDecimal bd = toBigDecimalOrNull(raw);
                    if (bd == null) {
                        continue;
                    }
                    nonNullCount++;
                    if (bd.compareTo(BigDecimal.valueOf(100)) == 0
                            || bd.compareTo(BigDecimal.valueOf(100.0)) == 0) {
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
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private AnalyticalClarificationException findClarification(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof AnalyticalClarificationException a) {
                return a;
            }
        }
        return null;
    }

    private DashboardResponse analyzeFile(String prompt, QueryIntent intent, DiscoveryResult file) {
        var data = fileAnalyticsAdapter.read(file.getPath());
        return dashboard(prompt, intent, data, "LOCAL_FILE : " + file.getPath());
    }

    private DashboardResponse dashboard(String prompt, QueryIntent intent, List data, String sql) {
        List safeData = data == null ? Collections.emptyList() : data;
        if (safeData.isEmpty()) {
            log.info("No records returned for prompt='{}'. Returning MESSAGE empty-state response.", prompt);
            String emptyMsg = "No matching records were found for the current filters or date range. Try widening the date window or checking the data horizon.";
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
        log.info("Resolved chartType={} for prompt='{}', records={}",
                resolvedChartType, prompt, safeData.size());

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

    private DashboardResponse fileSearch(String prompt) {
        List<String> available = localFileConnector.listAvailableFiles();
        if (available.isEmpty()) {
            return message(prompt, "No files available", "FILE");
        }
        String resolved = fileResolutionService.resolveFile(prompt, available);
        if (resolved == null || resolved.isBlank() || "NONE".equalsIgnoreCase(resolved)) {
            return message(prompt, "No matching file found", "FILE");
        }
        List<FileWidgetItem> files = localFileConnector.searchByExactFileName(resolved).stream()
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

    private FileWidgetItem fileItem(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        String type = n.endsWith(".csv") ? "CSV"
                : (n.endsWith(".xlsx") || n.endsWith(".xls")) ? "EXCEL"
                : n.endsWith(".pdf") ? "PDF" : "FILE";
        return new FileWidgetItem(
                p.getFileName().toString(),
                "/api/files/download?path=" + URLEncoder.encode(p.toString(), StandardCharsets.UTF_8),
                p.toFile().length(),
                type
        );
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