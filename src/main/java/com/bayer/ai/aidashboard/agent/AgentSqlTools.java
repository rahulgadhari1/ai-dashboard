package com.bayer.ai.aidashboard.agent;

import com.bayer.ai.aidashboard.adaptive.AdaptiveSqlEnablementGuard;
import com.bayer.ai.aidashboard.adaptive.AnalyticalSqlAstValidator;
import com.bayer.ai.aidashboard.adaptive.AnalyticalTemporalContract;
import com.bayer.ai.aidashboard.adaptive.CompiledExpressionPlan;
import com.bayer.ai.aidashboard.adaptive.ExistingSqlValidationGateway;
import com.bayer.ai.aidashboard.adaptive.GenericSemanticResolutionService;
import com.bayer.ai.aidashboard.adaptive.MultiFactCteSkeletonBuilder;
import com.bayer.ai.aidashboard.adaptive.ResolvedAnalyticalRequest;
import com.bayer.ai.aidashboard.adaptive.SchemaGraphService;
import com.bayer.ai.aidashboard.adaptive.SchemaKnowledgeService;
import com.bayer.ai.aidashboard.adaptive.SchemaSnapshot;
import com.bayer.ai.aidashboard.adaptive.SemanticPlanPromptService;
import com.bayer.ai.aidashboard.adaptive.SqlCandidateGenerator;
import com.bayer.ai.aidashboard.adaptive.SqlPipelineGuard;
import com.bayer.ai.aidashboard.adaptive.SqlPipelineIssue;
import com.bayer.ai.aidashboard.adaptive.SqlValidationGateway;
import com.bayer.ai.aidashboard.adaptive.StructuredAnalyticalIntentService;
import com.bayer.ai.aidashboard.adaptive.TemporalContractAdapter;
import com.bayer.ai.aidashboard.model.DiscoveryResult;
import com.bayer.ai.aidashboard.service.FileAnalyticsAdapter;
import com.bayer.ai.aidashboard.service.FileResolutionService;
import com.bayer.ai.aidashboard.service.LocalFileConnector;
import com.bayer.ai.aidashboard.service.SourceDiscoveryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class AgentSqlTools {

    private static final long CACHE_TTL_SEC = 60L;

    private record CacheEntry<T>(T value, long expiresAtSec) {
        boolean expired(long nowSec) {
            return nowSec >= expiresAtSec;
        }
    }

    private final AdaptiveSqlEnablementGuard enablementGuard;
    private final SchemaKnowledgeService schemaKnowledgeService;
    private final SchemaGraphService schemaGraphService;
    private final GenericSemanticResolutionService semanticResolutionService;
    private final StructuredAnalyticalIntentService structuredIntentService;
    private final SemanticPlanPromptService semanticPlanPromptService;
    private final MultiFactCteSkeletonBuilder cteSkeletonBuilder;
    private final TemporalContractAdapter temporalContractAdapter;
    private final SqlCandidateGenerator sqlCandidateGenerator;
    private final SqlPipelineGuard sqlPipelineGuard;
    private final AnalyticalSqlAstValidator analyticalSqlAstValidator;
    private final SqlValidationGateway sqlValidationGateway;
    private final JdbcTemplate jdbcTemplate;
    private final SourceDiscoveryService sourceDiscoveryService;
    private final LocalFileConnector localFileConnector;
    private final FileResolutionService fileResolutionService;
    private final FileAnalyticsAdapter fileAnalyticsAdapter;
    private final ObjectMapper objectMapper;

    private final Map<String, CacheEntry<ResolvedAnalyticalRequest>> resolvedCache = new ConcurrentHashMap<>();
    private final Map<String, CacheEntry<SchemaGraphService.SchemaGraph>> graphCache = new ConcurrentHashMap<>();

    @Tool(description = "Discover candidate database and file sources matching the user question.")
    public String discoverSources(String question) {
        List<DiscoveryResult> results = sourceDiscoveryService.discover(question);
        try {
            return objectMapper.writeValueAsString(results);
        } catch (Exception ex) {
            return results.toString();
        }
    }

    @Tool(description = "List available local analytics files and resolve the best match for the question.")
    public String resolveFile(String question) {
        List<String> available = localFileConnector.listAvailableFiles();
        if (available.isEmpty()) {
            return "NO_FILES_AVAILABLE";
        }
        String resolved = fileResolutionService.resolveFile(question, available);
        if (resolved == null || resolved.isBlank() || "NONE".equalsIgnoreCase(resolved)) {
            return "NO_MATCHING_FILE";
        }
        List<Path> matches = localFileConnector.searchByExactFileName(resolved);
        return matches.stream().map(Path::toString).collect(Collectors.joining("\n"));
    }

    @Tool(description = "Read and profile a local file path for analytics.")
    public String analyzeFilePath(String path) {
        List<?> rows = fileAnalyticsAdapter.read(path);
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "path", path,
                    "rowCount", rows == null ? 0 : rows.size(),
                    "sample", rows == null ? List.of() : rows.stream().limit(25).toList()
            ));
        } catch (Exception ex) {
            return "LOCAL_FILE : " + path + " rows=" + (rows == null ? 0 : rows.size());
        }
    }

    @Tool(description = "Inspect current database schema snapshot, tables, and foreign keys for a connectionId.")
    public String inspectSchema(String connectionId) {
        enablementGuard.requireAllowed(connectionId);
        SchemaSnapshot snap = schemaKnowledgeService.current(connectionId);
        String tables = snap.tables().stream()
                .map(t -> t.name() + "(" + t.columns().stream().map(SchemaSnapshot.ColumnInfo::name).collect(Collectors.joining(",")) + ")")
                .collect(Collectors.joining("; "));
        return "fingerprint=" + snap.fingerprint() + " dialect=" + snap.dialect() + " tables=" + tables;
    }

    @Tool(description = "Resolve semantic bindings, dimensions, measures, filters, grain, and rankings for a question.")
    public String resolveSemantics(String connectionId, String question) {
        enablementGuard.requireAllowed(connectionId);
        SchemaSnapshot snap = schemaKnowledgeService.current(connectionId);
        ResolvedAnalyticalRequest resolved = getOrResolve(connectionId, snap, question);
        if (resolved.needsClarification()) {
            return "CLARIFICATION_REQUIRED: " + resolved.clarificationQuestion();
        }
        return semanticPlanPromptService.build(resolved);
    }

    @Tool(description = "Build a deterministic multi-fact CTE skeleton from resolved semantics and schema graph.")
    public String buildCteSkeleton(String connectionId, String question) {
        enablementGuard.requireAllowed(connectionId);
        SchemaSnapshot snap = schemaKnowledgeService.current(connectionId);
        ResolvedAnalyticalRequest resolved = getOrResolve(connectionId, snap, question);
        AnalyticalTemporalContract temporal = temporalContractAdapter.resolve(resolved);
        SchemaGraphService.SchemaGraph graph = getOrBuildGraph(snap);
        var plan = cteSkeletonBuilder.build(snap, graph, resolved, temporal, CompiledExpressionPlan.empty(resolved));
        return plan.hasSkeleton() ? plan.sqlSkeleton() : "NO_SKELETON";
    }

    @Tool(description = "Generate a SQL candidate using the existing Spring AI SQL candidate generator and optional repair diagnostic.")
    public String generateSqlCandidate(String connectionId, String question, String diagnostic) {
        enablementGuard.requireAllowed(connectionId);
        SchemaSnapshot snap = schemaKnowledgeService.current(connectionId);
        ResolvedAnalyticalRequest resolved = getOrResolve(connectionId, snap, question);
        String prompt = semanticPlanPromptService.build(resolved);
        return sqlCandidateGenerator.generateResolved(
                question, snap, resolved, prompt, List.of(), diagnostic == null ? "" : diagnostic
        );
    }

    @Tool(description = "Validate a SQL candidate against pipeline guards, analytical AST rules, and validation gateway.")
    public String validateSqlCandidate(String connectionId, String question, String sql) {
        enablementGuard.requireAllowed(connectionId);
        SchemaSnapshot snap = schemaKnowledgeService.current(connectionId);
        ResolvedAnalyticalRequest resolved = getOrResolve(connectionId, snap, question);
        AnalyticalTemporalContract temporal = temporalContractAdapter.resolve(resolved);

        List<SqlPipelineIssue> issues = sqlPipelineGuard.check(snap, resolved, temporal, sql);
        if (!issues.isEmpty()) {
            return "INVALID_GUARD: " + issues.stream()
                    .map(i -> i.code() + ":" + i.message())
                    .collect(Collectors.joining("; "));
        }
        analyticalSqlAstValidator.validate(resolved, temporal, snap, sql);
        if (sqlValidationGateway instanceof ExistingSqlValidationGateway existing) {
            existing.validateWithQuestion(connectionId, snap, question, sql);
        } else {
            sqlValidationGateway.validate(connectionId, snap, sql);
        }
        return "VALID";
    }

    @Tool(description = "Execute a validated read-only SQL query and return JSON rows.")
    public String executeSql(String connectionId, String sql) {
        enablementGuard.requireAllowed(connectionId);
        List rows = jdbcTemplate.queryForList(sql);
        try {
            return objectMapper.writeValueAsString(rows);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize SQL result rows", ex);
        }
    }

    private ResolvedAnalyticalRequest getOrResolve(String connectionId, SchemaSnapshot snap, String question) {
        long now = Instant.now().getEpochSecond();
        String key = cacheKey(connectionId, snap.fingerprint(), question);
        CacheEntry<ResolvedAnalyticalRequest> existing = resolvedCache.get(key);
        if (existing != null && !existing.expired(now)) {
            return existing.value();
        }
        ResolvedAnalyticalRequest resolved = structuredIntentService.enrich(
                semanticResolutionService.resolve(connectionId, question)
        );
        if (resolvedCache.size() > 512) {
            resolvedCache.clear();
        }
        resolvedCache.put(key, new CacheEntry<>(resolved, now + CACHE_TTL_SEC));
        return resolved;
    }

    private SchemaGraphService.SchemaGraph getOrBuildGraph(SchemaSnapshot snap) {
        long now = Instant.now().getEpochSecond();
        String key = safeLower(snap.connectionId()) + "|" + safeLower(snap.fingerprint());
        CacheEntry<SchemaGraphService.SchemaGraph> existing = graphCache.get(key);
        if (existing != null && !existing.expired(now)) {
            return existing.value();
        }
        SchemaGraphService.SchemaGraph graph = schemaGraphService.build(snap);
        if (graphCache.size() > 128) {
            graphCache.clear();
        }
        graphCache.put(key, new CacheEntry<>(graph, now + CACHE_TTL_SEC));
        return graph;
    }

    private String cacheKey(String connectionId, String fingerprint, String question) {
        String normQ = question == null ? "" : question.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return safeLower(connectionId) + "|" + safeLower(fingerprint) + "|" + normQ;
    }

    private String safeLower(String v) {
        return v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
    }
}