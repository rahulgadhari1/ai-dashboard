package com.bayer.ai.aidashboard.adaptive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Fail-closed concept coverage gate. Approved bindings are authoritative. */
@Service
@Slf4j
public class SemanticConceptCoverageService {

    private static final int MAX_CONCEPTS = 30;
    private static final int MAX_CONCEPT_LENGTH = 200;
    private static final Set<String> NON_METRIC_TREND_WORDS = Set.of("trend", "trends");
    private static final Set<String> TEMPORAL_CONCEPT_WORDS = Set.of(
            "time", "date", "month", "monthly", "year", "yearly",
            "quarter", "quarterly", "week", "weekly", "day", "daily", "period", "timestamp"
    );
    private static final Set<String> DERIVABLE_CALC_TOKENS = Set.of(
            "ratio", "rate", "return", "roas", "roi", "ctr", "margin", "share", "contribution", "velocity", "efficiency"
    );
    private static final Set<String> TEMPORAL_DERIVABLE_MEASURE_TOKENS = Set.of(
            "expiry", "expire", "expiring", "expiration", "aging", "age",
            "window", "rolling", "lookback", "velocity", "deficit", "shortage", "gap"
    );
    private static final Set<String> VALUE_AMOUNT_TOKENS = Set.of(
            "revenue", "sale", "sales", "amount", "value", "total"
    );
    private static final List<String> INTERNAL_TABLE_PREFIXES = List.of(
            "ai_", "flyway_", "liquibase_", "schema_migrations", "pg_"
    );

    private final ChatClient chatClient;
    private final ObjectMapper mapper;
    private final SchemaKnowledgeService knowledge;
    private final SchemaGraphService schemaGraphService;
    private final MetricRegistry metricRegistry;

    public SemanticConceptCoverageService(ChatClient chatClient, ObjectMapper mapper) {
        this(chatClient, mapper, null, new SchemaGraphService(), new NoopMetricRegistry());
    }

    public SemanticConceptCoverageService(
            ChatClient chatClient,
            ObjectMapper mapper,
            @Nullable SchemaKnowledgeService knowledge,
            @Nullable SchemaGraphService schemaGraphService,
            @Nullable MetricRegistry metricRegistry
    ) {
        this.chatClient = chatClient;
        this.mapper = mapper;
        this.knowledge = knowledge;
        this.schemaGraphService = schemaGraphService == null ? new SchemaGraphService() : schemaGraphService;
        this.metricRegistry = metricRegistry == null ? new NoopMetricRegistry() : metricRegistry;
    }

    @Autowired
    public SemanticConceptCoverageService(
            ChatClient chatClient,
            ObjectMapper mapper,
            @Nullable SchemaKnowledgeService knowledge,
            @Nullable SchemaGraphService schemaGraphService,
            @Nullable ObjectProvider<MetricRegistry> metricRegistryProvider
    ) {
        this(
                chatClient,
                mapper,
                knowledge,
                schemaGraphService,
                metricRegistryProvider == null ? null : metricRegistryProvider.getIfAvailable(NoopMetricRegistry::new)
        );
    }

    public CoverageResult check(ResolvedAnalyticalRequest resolved) {
        return check(resolved, Set.of());
    }

    public CoverageResult check(ResolvedAnalyticalRequest resolved, Set<String> verifiedExpressions) {
        if (resolved == null || resolved.needsClarification()) {
            return CoverageResult.rejected(List.of("Semantic resolution incomplete"));
        }

        boolean hasTimeRequirement = resolved.timeRequirements() != null && !resolved.timeRequirements().isEmpty();

        Set<String> boundDimensions = names(resolved.dimensions());
        if (resolved.timeRequirements() != null) {
            for (var timeReq : resolved.timeRequirements()) {
                String normTerm = normalize(timeReq.dimensionTerm());
                if (!normTerm.isBlank()) {
                    boundDimensions.add(normTerm);
                }
                if (timeReq.granularity() != null && !"NONE".equalsIgnoreCase(timeReq.granularity())) {
                    boundDimensions.add(normalize(timeReq.granularity()));
                }
            }
        }
        if (resolved.aggregationGrain() != null) {
            for (String grainTerm : resolved.aggregationGrain()) {
                String normTerm = normalize(grainTerm);
                if (!normTerm.isBlank()) {
                    boundDimensions.add(normTerm);
                }
            }
        }
        if (resolved.filters() != null) {
            for (var filter : resolved.filters()) {
                String normTerm = normalize(filter.dimensionTerm());
                if (!normTerm.isBlank()) {
                    boundDimensions.add(normTerm);
                }
            }
        }

        Set<String> boundMeasures = names(resolved.measures());
        Set<String> boundCalculations = new LinkedHashSet<>();
        for (String term : verifiedExpressions) {
            String normalized = normalize(term);
            if (!normalized.isBlank()) boundCalculations.add(normalized);
        }
        for (var calculation : resolved.calculations()) {
            boundCalculations.add(normalize(calculation.businessTerm()));
        }

        List<String> missing = new ArrayList<>();
        try {
            String response = chatClient.prompt().system("""
                    Extract ALL explicitly requested analytical concepts from the user's question.
                    Return ONLY a JSON object with three arrays of strings:
                    {"dimensions":[],"measures":[],"calculations":[]}.
                    Dimensions are grouping, breakdown, filter, and time attributes.
                    Measures are base numeric quantities, totals, and counts.
                    Calculations are derived metrics such as ratios, rates, and growth.
                    Preserve business terms; do not invent concepts or write SQL.
                    Use empty arrays when none are requested. No markdown.
                    Example: Show total sales by category
                    {"dimensions":["category"],"measures":["sales"],"calculations":[]}
                    """).user(resolved.originalQuestion()).call().content();

            if (response == null || response.isBlank()) {
                return CoverageResult.rejected(List.of("Concept extraction returned no result"));
            }

            JsonNode root = mapper.readTree(cleanJson(response));
            if (root == null || !root.isObject()) {
                return CoverageResult.rejected(List.of("Concept extraction did not return a JSON object"));
            }

            Map<String, Set<String>> approvedBindings = new LinkedHashMap<>();
            approvedBindings.put("dimensions", boundDimensions);
            approvedBindings.put("measures", boundMeasures);
            approvedBindings.put("calculations", boundCalculations);

            int extractedCount = 0;
            for (Map.Entry<String, Set<String>> entry : approvedBindings.entrySet()) {
                String key = entry.getKey();
                JsonNode values = root.get(key);
                if (values == null || !values.isArray()) {
                    return CoverageResult.rejected(List.of("Missing or invalid concept array: " + key));
                }
                if (values.size() > MAX_CONCEPTS) {
                    return CoverageResult.rejected(List.of("Too many concepts in: " + key));
                }
                for (JsonNode value : values) {
                    if (!value.isTextual() || value.asText().isBlank()
                            || value.asText().length() > MAX_CONCEPT_LENGTH) {
                        return CoverageResult.rejected(List.of("Invalid extracted concept in: " + key));
                    }
                    String conceptText = value.asText();
                    String normConcept = normalize(conceptText);
                    if ("calculations".equals(key)
                            && NON_METRIC_TREND_WORDS.contains(normConcept)
                            && !matchesApproved(entry.getValue(), conceptText)) {
                        log.debug("Ignoring non-metric trend term '{}' in calculations coverage check", conceptText);
                        continue;
                    }
                    extractedCount++;
                    boolean covered = matchesApproved(entry.getValue(), conceptText)
                            || ("dimensions".equals(key) && hasTimeRequirement && isTemporalConcept(conceptText))
                            || ("measures".equals(key) && matchesApproved(boundCalculations, conceptText))
                            || ("measures".equals(key) && isRegistryOrSchemaDerivableMeasure(resolved, boundMeasures, conceptText))
                            || ("measures".equals(key) && isValueFamilyMeasureCovered(resolved, conceptText))
                            || ("calculations".equals(key) && isDerivableCalculation(resolved, boundMeasures, conceptText));
                    if (!covered) {
                        missing.add(key + ": " + conceptText);
                    }
                }
            }

            if (extractedCount == 0 && boundDimensions.isEmpty() && boundMeasures.isEmpty() && boundCalculations.isEmpty()) {
                missing.add("No analytical concepts extracted; coverage cannot be established");
            }
            for (var calculation : resolved.calculations()) {
                if (!matchesApproved(boundMeasures, calculation.numeratorTerm())) {
                    missing.add("Missing numerator dependency: " + calculation.numeratorTerm());
                }
                if (!matchesApproved(boundMeasures, calculation.denominatorTerm())) {
                    missing.add("Missing denominator dependency: " + calculation.denominatorTerm());
                }
            }

            if (!missing.isEmpty()) {
                log.warn("Semantic coverage incomplete. connection={}, missing={}",
                        resolved.connectionId(), missing);
                return CoverageResult.rejected(missing);
            }
            log.info("Semantic coverage verified. connection={}, dimensions={}, measures={}, calculations={}",
                    resolved.connectionId(), boundDimensions.size(), boundMeasures.size(), boundCalculations.size());
            return CoverageResult.accepted();
        } catch (Exception ex) {
            log.error("Semantic concept extraction failed: {}: {}",
                    ex.getClass().getName(), ex.getMessage(), ex);
            return CoverageResult.rejected(List.of(
                    "Concept extraction could not be validated: " + ex.getClass().getSimpleName()
                            + ": " + String.valueOf(ex.getMessage())));
        }
    }

    private boolean isValueFamilyMeasureCovered(ResolvedAnalyticalRequest resolved, String conceptText) {
        if (resolved == null || knowledge == null) {
            return false;
        }
        Set<String> tokens = singularTokens(normalize(conceptText));
        if (tokens.stream().noneMatch(VALUE_AMOUNT_TOKENS::contains)) {
            return false;
        }
        SchemaSnapshot snapshot = knowledge.current(resolved.connectionId());
        if (snapshot == null || snapshot.tables() == null) {
            return false;
        }

        Set<String> dimTables = new LinkedHashSet<>();
        for (var d : resolved.dimensions()) {
            if (d.table() != null && !d.table().isBlank()) {
                dimTables.add(d.table().toLowerCase(Locale.ROOT));
            }
        }
        SchemaGraphService.SchemaGraph graph = schemaGraphService.build(snapshot);
        Set<String> reachable = dimTables.isEmpty() ? Set.of() : graph.reachableTables(dimTables, 2);

        int numericValueCols = 0;
        for (var table : snapshot.tables()) {
            if (table.name() == null || table.columns() == null) {
                continue;
            }
            String tLower = table.name().toLowerCase(Locale.ROOT);
            if (isInternalTable(tLower)) {
                continue;
            }
            if (!reachable.isEmpty() && !reachable.contains(tLower)) {
                continue;
            }
            for (var col : table.columns()) {
                String cLower = col.name() == null ? "" : col.name().toLowerCase(Locale.ROOT);
                String jdbc = col.jdbcType() == null ? "" : col.jdbcType().toLowerCase(Locale.ROOT);
                boolean isNumeric = jdbc.matches(".*(int|bigint|smallint|numeric|decimal|double|float|real|money).*");
                if (isNumeric && VALUE_AMOUNT_TOKENS.stream().anyMatch(cLower::contains)) {
                    numericValueCols++;
                }
            }
        }
        if (numericValueCols >= 1) {
            log.debug("Allowing value-family measure '{}' via {} reachable numeric columns", conceptText, numericValueCols);
            return true;
        }
        return false;
    }

    private boolean isInternalTable(String tableNameLower) {
        for (String prefix : INTERNAL_TABLE_PREFIXES) {
            if (tableNameLower.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private boolean isDerivableCalculation(
            ResolvedAnalyticalRequest resolved,
            Set<String> boundMeasures,
            String conceptText
    ) {
        if (boundMeasures.isEmpty()) {
            return false;
        }
        if (metricRegistry.find(resolved.connectionId(), resolved.schemaFingerprint(), conceptText).isPresent()) {
            return true;
        }
        Set<String> tokens = singularTokens(normalize(conceptText));
        if (tokens.stream().anyMatch(DERIVABLE_CALC_TOKENS::contains)) {
            log.debug("Allowing derivable calculation '{}' over {} bound measures", conceptText, boundMeasures.size());
            return true;
        }
        return false;
    }

    private boolean isRegistryOrSchemaDerivableMeasure(
            ResolvedAnalyticalRequest resolved,
            Set<String> boundMeasures,
            String conceptText
    ) {
        if (boundMeasures.isEmpty()) {
            return false;
        }
        if (metricRegistry.find(resolved.connectionId(), resolved.schemaFingerprint(), conceptText).isPresent()) {
            return true;
        }
        if (knowledge == null) {
            return false;
        }
        SchemaSnapshot snapshot = knowledge.current(resolved.connectionId());
        if (snapshot == null || snapshot.tables() == null || snapshot.tables().isEmpty()) {
            return false;
        }

        Set<String> seeds = new LinkedHashSet<>();
        for (var m : resolved.measures()) {
            if (m.table() != null && !m.table().isBlank()) seeds.add(m.table().toLowerCase(Locale.ROOT));
        }
        for (var d : resolved.dimensions()) {
            if (d.table() != null && !d.table().isBlank()) seeds.add(d.table().toLowerCase(Locale.ROOT));
        }
        SchemaGraphService.SchemaGraph graph = schemaGraphService.build(snapshot);
        Set<String> reachableTables = seeds.isEmpty() ? Set.of() : graph.reachableTables(seeds, 2);

        Set<String> candTokens = singularTokens(normalize(conceptText));
        if (candTokens.isEmpty()) {
            return false;
        }

        Set<String> schemaTokens = new LinkedHashSet<>();
        boolean hasNumericProfile = false;
        boolean hasTemporalProfile = false;
        for (var entry : graph.profiles().entrySet()) {
            if (!reachableTables.isEmpty() && !reachableTables.contains(entry.getKey())) {
                continue;
            }
            SchemaGraphService.TableProfile profile = entry.getValue();
            if (!profile.numericColumns().isEmpty()) hasNumericProfile = true;
            if (!profile.temporalColumns().isEmpty()) hasTemporalProfile = true;
            for (String col : profile.numericColumns()) {
                schemaTokens.addAll(singularTokens(normalize(col)));
            }
            for (String col : profile.temporalColumns()) {
                schemaTokens.addAll(singularTokens(normalize(col)));
            }
        }

        boolean hasTokenOverlap = candTokens.stream().anyMatch(schemaTokens::contains);
        boolean hasGenericTemporalMeasureSignal = hasNumericProfile
                && hasTemporalProfile
                && candTokens.stream().anyMatch(t ->
                TEMPORAL_DERIVABLE_MEASURE_TOKENS.contains(t) || t.startsWith("expir"));

        if (hasNumericProfile && hasTemporalProfile && (hasTokenOverlap || hasGenericTemporalMeasureSignal)) {
            log.debug("Allowing structurally derivable measure '{}' via matching schema column tokens", conceptText);
            return true;
        }
        return false;
    }

    private boolean isTemporalConcept(String candidate) {
        Set<String> tokens = singularTokens(normalize(candidate));
        return tokens.stream().anyMatch(TEMPORAL_CONCEPT_WORDS::contains);
    }

    private boolean matchesApproved(Set<String> approvedTerms, String candidate) {
        String normCandidate = normalize(candidate);
        if (normCandidate.isBlank() || approvedTerms.isEmpty()) {
            return false;
        }
        if (approvedTerms.contains(normCandidate)) {
            return true;
        }
        Set<String> candTokens = singularTokens(normCandidate);
        if (candTokens.isEmpty()) {
            return false;
        }
        for (String approved : approvedTerms) {
            Set<String> appTokens = singularTokens(approved);
            if (!appTokens.isEmpty()
                    && (appTokens.containsAll(candTokens) || candTokens.containsAll(appTokens))) {
                return true;
            }
        }
        return false;
    }

    private Set<String> singularTokens(String normalized) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : normalized.split("\\s+")) {
            if (raw.isBlank()) {
                continue;
            }
            if (raw.endsWith("ies") && raw.length() > 4) {
                out.add(raw.substring(0, raw.length() - 3) + "y");
            } else if (raw.endsWith("s") && !raw.endsWith("ss") && raw.length() > 3) {
                out.add(raw.substring(0, raw.length() - 1));
            } else {
                out.add(raw);
            }
        }
        return out;
    }

    private Set<String> names(List<ResolvedAnalyticalRequest.Binding> bindings) {
        Set<String> result = new LinkedHashSet<>();
        for (var binding : bindings) {
            result.add(normalize(binding.businessTerm()));
        }
        return result;
    }

    private String cleanJson(String response) {
        return response.trim()
                .replaceFirst("(?is)^```(?:json)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .trim();
    }

    private String normalize(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ").trim();
    }

    public record CoverageResult(boolean complete, List<String> missingConcepts) {
        public CoverageResult {
            missingConcepts = List.copyOf(missingConcepts);
        }

        public static CoverageResult accepted() {
            return new CoverageResult(true, List.of());
        }

        public static CoverageResult rejected(List<String> missing) {
            return new CoverageResult(false, missing);
        }

        public void requireComplete() {
            if (!complete) {
                throw new IllegalArgumentException(
                        "Semantic concept coverage incomplete: " + String.join("; ", missingConcepts));
            }
        }
    }
}