package com.bayer.ai.aidashboard.adaptive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@Slf4j
public class StructuredAnalyticalIntentService {

    private static final Set<String> TIME_WORDS = Set.of(
            "time", "date", "month", "monthly", "year", "yearly",
            "quarter", "quarterly", "week", "weekly", "day", "daily", "period", "timestamp"
    );

    private static final Set<String> COMPLEX_INTENT_HINTS = Set.of(
            "top", "bottom", "rank", "ranking", "filter", "where", "only",
            "exclude", "without", "between", "since", "before", "after",
            "month", "monthly", "year", "yearly", "quarter", "quarterly",
            "week", "weekly", "day", "daily", "trend", "over time", "sort", "order"
    );

    private static final Set<String> ALLOWED_OPERATORS = Set.of(
            "EQ", "NE", "GT", "GE", "LT", "LE", "IN"
    );

    private static final Set<String> ALLOWED_GRANULARITIES = Set.of(
            "DAY", "WEEK", "MONTH", "QUARTER", "YEAR", "NONE"
    );

    private final ChatClient chatClient;
    private final ObjectMapper mapper;
    private final SchemaKnowledgeService knowledge;
    private final SemanticDefinitionRepository definitions;
    private final SchemaGraphService schemaGraphService;
    private final TemporalContractExtractor temporalContractExtractor;

    @Value("${dashboard.adaptive.intent-enrichment.skip-when-resolved:false}")
    private boolean skipWhenResolved;

    public StructuredAnalyticalIntentService(
            ChatClient chatClient,
            ObjectMapper mapper,
            SchemaKnowledgeService knowledge,
            SemanticDefinitionRepository definitions
    ) {
        this(chatClient, mapper, knowledge, definitions, new SchemaGraphService(), new TemporalContractExtractor());
    }

    @Autowired
    public StructuredAnalyticalIntentService(
            ChatClient chatClient,
            ObjectMapper mapper,
            SchemaKnowledgeService knowledge,
            SemanticDefinitionRepository definitions,
            SchemaGraphService schemaGraphService,
            TemporalContractExtractor temporalContractExtractor
    ) {
        this.chatClient = chatClient;
        this.mapper = mapper;
        this.knowledge = knowledge;
        this.definitions = definitions;
        this.schemaGraphService = schemaGraphService == null ? new SchemaGraphService() : schemaGraphService;
        this.temporalContractExtractor = temporalContractExtractor == null
                ? new TemporalContractExtractor() : temporalContractExtractor;
    }

    public ResolvedAnalyticalRequest enrich(ResolvedAnalyticalRequest base) {
        Objects.requireNonNull(base, "Resolved request cannot be null");

        if (base.needsClarification()) {
            return base;
        }
        SemanticExpressionPreflight.requireValid(base);
        if (shouldFastPath(base)) {
            return base;
        }

        List<ResolvedAnalyticalRequest.Binding> enrichedDimensions = new ArrayList<>(base.dimensions());
        List<String> knownDimensionTerms = new ArrayList<>();
        List<String> knownMeasureTerms = new ArrayList<>();

        for (var b : enrichedDimensions) {
            if (b.businessTerm() != null && !b.businessTerm().isBlank()) knownDimensionTerms.add(b.businessTerm());
        }
        for (var b : base.measures()) {
            if (b.businessTerm() != null && !b.businessTerm().isBlank()) knownMeasureTerms.add(b.businessTerm());
        }
        for (var c : base.calculations()) {
            if (c.businessTerm() != null && !c.businessTerm().isBlank()) knownMeasureTerms.add(c.businessTerm());
        }

        log.info("Enriching structured analytical intent. connection={}, dimensions={}, measures={}, question='{}'",
                base.connectionId(), knownDimensionTerms, knownMeasureTerms, base.originalQuestion());

        TemporalContract temporalContract = temporalContractExtractor.extract(base.originalQuestion());
        SchemaSnapshot snapshot = knowledge == null ? null : knowledge.current(base.connectionId());
        SchemaGraphService.SchemaGraph graph = snapshot == null ? null : schemaGraphService.build(snapshot);

        String response = null;
        try {
            response = chatClient.prompt()
                    .system("""
                            Extract structured analytical requirements from the question.

                            Available approved dimension terms:
                            %s

                            Available approved measure terms:
                            %s

                            Return exactly one valid JSON object:
                            {
                              "filters": [],
                              "timeRequirements": [],
                              "rankings": [],
                              "aggregationGrain": [],
                              "sorting": []
                            }

                            Rules:
- Return all five keys. Use empty arrays when absent.
- Do not invent filters, rankings, dates, or sorting.
- Use exact terms from the approved lists above when available.
- For "top N <entity> by <measure>", put <entity> in aggregationGrain and leave partitionTerms EMPTY ([]).
- Only add timeRequirements when the question asks for a time-series breakdown or explicit date range.
- Rolling/lookback windows (e.g. "last 30 days", "under 90 days") do NOT require time bucketing.
- Always use "ASC" or "DESC" for direction fields (never null).
- Return JSON only, no Markdown.
                            """.formatted(
                            knownDimensionTerms.isEmpty() ? "(none provided)" : String.join(", ", knownDimensionTerms),
                            knownMeasureTerms.isEmpty() ? "(none provided)" : String.join(", ", knownMeasureTerms)
                    ))
                    .user(base.originalQuestion())
                    .call()
                    .content();

            if (response == null || response.isBlank()) {
                throw new IllegalArgumentException("LLM returned an empty analytical intent response");
            }

            JsonNode root = mapper.readTree(cleanJson(response));
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Analytical intent must be a JSON object");
            }

            List<ResolvedAnalyticalRequest.FilterRequirement> filters = parseFilters(root);
            List<ResolvedAnalyticalRequest.TimeRequirement> times = parseTimes(root);
            List<String> grain = parseGrain(root);
            List<ResolvedAnalyticalRequest.RankingRequirement> rankings = parseRankings(root, grain);
            List<ResolvedAnalyticalRequest.SortRequirement> sorting = parseSorting(root);

            Set<String> dimensions = new LinkedHashSet<>();
            Set<String> measures = new LinkedHashSet<>();
            for (var b : enrichedDimensions) {
                String norm = normalize(b.businessTerm());
                if (!norm.isBlank()) dimensions.add(norm);
            }
            for (var b : base.measures()) {
                String norm = normalize(b.businessTerm());
                if (!norm.isBlank()) measures.add(norm);
            }
            for (var c : base.calculations()) {
                String norm = normalize(c.businessTerm());
                if (!norm.isBlank()) measures.add(norm);
            }

            Set<String> allKnown = new LinkedHashSet<>(dimensions);
            allKnown.addAll(measures);
            List<String> missing = new ArrayList<>(base.unresolvedConcepts());
            Set<String> resolvedTemporalTerms = new LinkedHashSet<>();

            List<ResolvedAnalyticalRequest.FilterRequirement> resolvedFilters = new ArrayList<>();
            for (var f : filters) {
                String matched = resolveDimensionTerm(base, snapshot, graph, f.dimensionTerm(), enrichedDimensions, dimensions, allKnown);
                if (matched == null) missing.add("Unbound concept: " + f.dimensionTerm());
                else resolvedFilters.add(new ResolvedAnalyticalRequest.FilterRequirement(matched, f.operator(), f.literal()));
            }

            List<ResolvedAnalyticalRequest.TimeRequirement> resolvedTimes = new ArrayList<>();
            for (var t : times) {
                boolean bucketRequested = temporalContract.requiresTimeBucketing()
                        || (t.granularity() != null && !"NONE".equalsIgnoreCase(t.granularity()))
                        || t.startInclusive() != null
                        || t.endExclusive() != null;
                if (!bucketRequested && !temporalContract.hasLookbackWindow()) {
                    continue;
                }
                String matched = resolveTerm(dimensions, t.dimensionTerm());
                if (matched == null && isTemporalWord(t.dimensionTerm())) {
                    matched = normalize(t.dimensionTerm());
                    resolvedTemporalTerms.add(matched);
                    ensureTemporalDimensionBinding(base, snapshot, graph, t, enrichedDimensions, dimensions, allKnown);
                }
                if (matched == null) missing.add("Unbound concept: " + t.dimensionTerm());
                else resolvedTimes.add(new ResolvedAnalyticalRequest.TimeRequirement(
                        matched, t.granularity(), t.startInclusive(), t.endExclusive()
                ));
            }

            if (resolvedTimes.isEmpty() && temporalContract.requiresTimeBucketing()) {
                String gran = temporalContract.buckets().get(0);
                String term = "time." + gran.toLowerCase(Locale.ROOT);
                ResolvedAnalyticalRequest.TimeRequirement inferred =
                        new ResolvedAnalyticalRequest.TimeRequirement(term, gran, null, null);
                resolvedTimes.add(inferred);
                resolvedTemporalTerms.add(normalize(term));
                ensureTemporalDimensionBinding(base, snapshot, graph, inferred, enrichedDimensions, dimensions, allKnown);
            }

            List<ResolvedAnalyticalRequest.RankingRequirement> resolvedRankings = new ArrayList<>();
            for (var r : rankings) {
                String matchedMeasure = resolveTerm(measures, r.measureTerm());
                if (matchedMeasure == null) missing.add("Unbound concept: " + r.measureTerm());
                List<String> resolvedPartitions = new ArrayList<>();
                for (String p : r.partitionTerms()) {
                    String matchedPart = resolveDimensionTerm(base, snapshot, graph, p, enrichedDimensions, dimensions, allKnown);
                    if (matchedPart == null) missing.add("Unbound concept: " + p);
                    else resolvedPartitions.add(matchedPart);
                }
                resolvedRankings.add(new ResolvedAnalyticalRequest.RankingRequirement(
                        matchedMeasure != null ? matchedMeasure : r.measureTerm(), r.direction(), resolvedPartitions, r.topN()
                ));
            }

            List<String> resolvedGrain = new ArrayList<>();
            for (String term : grain) {
                String matched = resolveTerm(dimensions, term);
                if (matched == null && isTemporalWord(term) && temporalContract.requiresTimeBucketing()) {
                    matched = normalize(term);
                    resolvedTemporalTerms.add(matched);
                    ensureTemporalDimensionBinding(
                            base, snapshot, graph,
                            new ResolvedAnalyticalRequest.TimeRequirement(term, temporalContract.buckets().get(0), null, null),
                            enrichedDimensions, dimensions, allKnown
                    );
                }
                if (matched == null) {
                    matched = resolveDimensionTerm(base, snapshot, graph, term, enrichedDimensions, dimensions, allKnown);
                }
                if (matched == null) missing.add("Unbound concept: " + term);
                else resolvedGrain.add(matched);
            }

            Set<String> sortableTerms = new LinkedHashSet<>(allKnown);
            sortableTerms.addAll(resolvedTemporalTerms);

            List<ResolvedAnalyticalRequest.SortRequirement> resolvedSorting = new ArrayList<>();
            for (var s : sorting) {
                String matched = resolveTerm(sortableTerms, s.conceptTerm());
                if (matched == null && isTemporalWord(s.conceptTerm()) && !resolvedTemporalTerms.isEmpty()) {
                    matched = resolvedTemporalTerms.iterator().next();
                }
                if (matched == null) missing.add("Unbound sort concept: " + s.conceptTerm());
                else resolvedSorting.add(new ResolvedAnalyticalRequest.SortRequirement(matched, s.direction()));
            }

            List<String> uniqueMissing = new ArrayList<>(new LinkedHashSet<>(missing));
            boolean needsClarification = !uniqueMissing.isEmpty();
            return new ResolvedAnalyticalRequest(
                    base.connectionId(), base.schemaFingerprint(), base.originalQuestion(),
                    enrichedDimensions, base.measures(), base.calculations(), uniqueMissing, needsClarification,
                    needsClarification ? "Unresolved analytical requirements: " + String.join("; ", uniqueMissing) : null,
                    resolvedFilters, resolvedTimes, resolvedRankings, resolvedGrain, resolvedSorting
            );
        } catch (Exception ex) {
            log.warn("Structured analytical intent extraction failed: {}: {} | rawResponse={}",
                    ex.getClass().getSimpleName(), ex.getMessage(), response);
            return new ResolvedAnalyticalRequest(
                    base.connectionId(), base.schemaFingerprint(), base.originalQuestion(),
                    enrichedDimensions, base.measures(), base.calculations(),
                    List.of("Intent extraction failed: " + ex.getMessage()), true,
                    "Unable to verify all analytical requirements"
            );
        }
    }

    private String resolveDimensionTerm(
            ResolvedAnalyticalRequest base,
            SchemaSnapshot snapshot,
            SchemaGraphService.SchemaGraph graph,
            String candidateTerm,
            List<ResolvedAnalyticalRequest.Binding> enrichedDimensions,
            Set<String> dimensions,
            Set<String> allKnown
    ) {
        String matched = resolveTerm(dimensions, candidateTerm);
        if (matched != null) {
            return matched;
        }
        ResolvedAnalyticalRequest.Binding fallback = resolveDimensionFromCatalogOrSnapshot(base, snapshot, graph, candidateTerm);
        if (fallback != null) {
            addDimensionBinding(fallback, enrichedDimensions, dimensions, allKnown);
            return normalize(fallback.businessTerm());
        }
        return null;
    }

    private List<ResolvedAnalyticalRequest.FilterRequirement> parseFilters(JsonNode root) {
        List<ResolvedAnalyticalRequest.FilterRequirement> filters = new ArrayList<>();
        for (JsonNode node : array(root, "filters")) {
            if (node == null || !node.isObject()) continue;
            String dimTerm = firstNonBlankText(node, "dimensionTerm", "dimension", "field");
            String operator = optionalText(node, "operator");
            String literal = optionalText(node, "literal");
            if (dimTerm == null || operator == null || literal == null) continue;
            String opUpper = operator.toUpperCase(Locale.ROOT);
            if (!ALLOWED_OPERATORS.contains(opUpper)) continue;
            filters.add(new ResolvedAnalyticalRequest.FilterRequirement(dimTerm, opUpper, literal));
        }
        return filters;
    }

    private List<ResolvedAnalyticalRequest.TimeRequirement> parseTimes(JsonNode root) {
        List<ResolvedAnalyticalRequest.TimeRequirement> times = new ArrayList<>();
        for (JsonNode node : array(root, "timeRequirements")) {
            if (node == null || !node.isObject()) continue;
            String dimTerm = firstNonBlankText(node, "dimensionTerm", "dimension", "field");
            String granularity = optionalText(node, "granularity");
            if (dimTerm == null && granularity == null) continue;
            String granUpper = granularity == null ? "NONE" : granularity.toUpperCase(Locale.ROOT);
            if (!ALLOWED_GRANULARITIES.contains(granUpper)) granUpper = "NONE";
            String effectiveTerm = (dimTerm != null && !dimTerm.isBlank())
                    ? dimTerm
                    : ("NONE".equals(granUpper) ? "time" : "time." + granUpper.toLowerCase(Locale.ROOT));
            times.add(new ResolvedAnalyticalRequest.TimeRequirement(
                    effectiveTerm, granUpper, optionalText(node, "startInclusive"), optionalText(node, "endExclusive")
            ));
        }
        return times;
    }

    private List<String> parseGrain(JsonNode root) {
        List<String> grain = new ArrayList<>();
        for (JsonNode node : array(root, "aggregationGrain")) {
            if (node != null && node.isTextual() && !node.asText().isBlank()) {
                grain.add(node.asText().trim());
            }
        }
        return grain;
    }

    private List<ResolvedAnalyticalRequest.RankingRequirement> parseRankings(JsonNode root, List<String> grain) {
        List<ResolvedAnalyticalRequest.RankingRequirement> rankings = new ArrayList<>();
        for (JsonNode node : array(root, "rankings")) {
            if (node == null || !node.isObject()) continue;
            String measureTerm = firstNonBlankText(node, "measureTerm", "measure", "metric");
            if (measureTerm == null) continue;
            String direction = normalizeDirection(optionalText(node, "direction"));
            String inlineGrain = optionalText(node, "aggregationGrain");
            if (inlineGrain != null && grain.isEmpty()) grain.add(inlineGrain);
            List<String> partitions = new ArrayList<>();
            for (JsonNode partition : array(node, "partitionTerms")) {
                if (partition != null && partition.isTextual() && !partition.asText().isBlank()) {
                    partitions.add(partition.asText().trim());
                }
            }
            rankings.add(new ResolvedAnalyticalRequest.RankingRequirement(
                    measureTerm, direction, partitions, parseTopN(node.get("topN"))
            ));
        }
        return rankings;
    }

    private List<ResolvedAnalyticalRequest.SortRequirement> parseSorting(JsonNode root) {
        List<ResolvedAnalyticalRequest.SortRequirement> sorting = new ArrayList<>();
        for (JsonNode node : array(root, "sorting")) {
            if (node == null || !node.isObject()) continue;
            String conceptTerm = firstNonBlankText(node, "conceptTerm", "measureTerm", "dimensionTerm", "field");
            if (conceptTerm == null) continue;
            sorting.add(new ResolvedAnalyticalRequest.SortRequirement(
                    conceptTerm, normalizeDirection(optionalText(node, "direction"))
            ));
        }
        return sorting;
    }

    private void ensureTemporalDimensionBinding(
            ResolvedAnalyticalRequest base,
            SchemaSnapshot snapshot,
            SchemaGraphService.SchemaGraph graph,
            ResolvedAnalyticalRequest.TimeRequirement timeReq,
            List<ResolvedAnalyticalRequest.Binding> enrichedDimensions,
            Set<String> dimensions,
            Set<String> allKnown
    ) {
        String term = timeReq.dimensionTerm();
        if (term == null || term.isBlank()) return;
        String normTerm = normalize(term);
        if (dimensions.contains(normTerm)) return;

        Set<String> candidateTables = collectReachableTables(base, snapshot, graph);
        String schema = null;
        String table = null;
        String column = null;
        String jdbcType = "DATE";

        if (graph != null) {
            List<String> tempCols = graph.temporalColumnsFor(candidateTables);
            if (!tempCols.isEmpty()) {
                String first = tempCols.get(0);
                int dot = first.indexOf('.');
                if (dot > 0) {
                    table = first.substring(0, dot);
                    column = first.substring(dot + 1);
                    SchemaGraphService.TableProfile profile = graph.profiles().get(table.toLowerCase(Locale.ROOT));
                    if (profile != null) schema = profile.schema();
                }
            }
        }

        addDimensionBinding(
                new ResolvedAnalyticalRequest.Binding(
                        term, schema, table, column, jdbcType, "TIME", timeReq.granularity()
                ),
                enrichedDimensions, dimensions, allKnown
        );
    }

    private ResolvedAnalyticalRequest.Binding resolveDimensionFromCatalogOrSnapshot(
            ResolvedAnalyticalRequest base,
            SchemaSnapshot snapshot,
            SchemaGraphService.SchemaGraph graph,
            String candidateTerm
    ) {
        if (snapshot == null) return null;
        Set<String> candidateTokens = singularTokens(normalize(candidateTerm));
        if (candidateTokens.isEmpty()) return null;

        if (definitions != null) {
            List<SemanticDefinitionRepository.Definition> approved =
                    definitions.approved(base.connectionId(), base.schemaFingerprint());
            if (approved != null) {
                var matchingDefs = approved.stream()
                        .filter(def -> "DIMENSION".equalsIgnoreCase(def.kind()))
                        .filter(def -> singularTokens(normalize(def.term())).containsAll(candidateTokens)
                                || singularTokens(normalize(def.column())).containsAll(candidateTokens))
                        .toList();
                if (!matchingDefs.isEmpty()) {
                    var chosen = matchingDefs.stream()
                            .max(Comparator.comparingInt(def -> scoreDefinition(def, candidateTokens)))
                            .orElse(matchingDefs.get(0));
                    return new ResolvedAnalyticalRequest.Binding(
                            chosen.term(), chosen.schema(), chosen.table(), chosen.column(),
                            "VARCHAR", "DIMENSION", chosen.aggregation()
                    );
                }
            }
        }

        if (snapshot.tables() == null || snapshot.tables().isEmpty()) {
            return null;
        }

        Set<String> reachableTables = collectReachableTables(base, snapshot, graph);

        SchemaSnapshot.TableInfo bestTable = null;
        SchemaSnapshot.ColumnInfo bestCol = null;
        int bestScore = 0;
        boolean tie = false;

        for (var table : snapshot.tables()) {
            if (table.name() == null || table.columns() == null) continue;
            String tableNorm = normalize(table.name());
            Set<String> tableTokens = singularTokens(tableNorm);
            boolean tableMatches = tableTokens.containsAll(candidateTokens)
                    || candidateTokens.stream().anyMatch(tableTokens::contains);
            boolean reachable = reachableTables.isEmpty() || reachableTables.contains(table.name().toLowerCase(Locale.ROOT));

            for (var col : table.columns()) {
                if (col.name() == null) continue;
                String colNorm = normalize(col.name());
                Set<String> colTokens = singularTokens(colNorm);
                boolean colMatches = colTokens.containsAll(candidateTokens)
                        || candidateTokens.stream().anyMatch(colTokens::contains);
                if (!tableMatches && !colMatches) continue;

                int score = (reachable ? 10 : 0)
                        + (tableTokens.containsAll(candidateTokens) ? 5 : 0)
                        + (colTokens.containsAll(candidateTokens) ? 5 : 0)
                        + (colNorm.endsWith(" name") || colNorm.endsWith(" code") || colNorm.equals("name") ? 3 : 0)
                        + (colNorm.endsWith(" id") ? 1 : 0);

                if (score > bestScore) {
                    bestScore = score;
                    bestTable = table;
                    bestCol = col;
                    tie = false;
                } else if (score == bestScore && bestCol != null && !bestCol.name().equalsIgnoreCase(col.name())) {
                    tie = true;
                }
            }
        }

        if (bestTable != null && bestCol != null && !tie) {
            return new ResolvedAnalyticalRequest.Binding(
                    candidateTerm.trim(), bestTable.schema(), bestTable.name(), bestCol.name(),
                    bestCol.jdbcType() == null ? "VARCHAR" : bestCol.jdbcType(), "DIMENSION", null
            );
        }
        return null;
    }

    private int scoreDefinition(SemanticDefinitionRepository.Definition def, Set<String> candidateTokens) {
        int score = 0;
        Set<String> termTokens = singularTokens(normalize(def.term()));
        Set<String> colTokens = singularTokens(normalize(def.column()));
        score += (int) candidateTokens.stream().filter(termTokens::contains).count() * 4;
        score += (int) candidateTokens.stream().filter(colTokens::contains).count() * 4;
        if (termTokens.equals(candidateTokens) || colTokens.equals(candidateTokens)) score += 6;
        return score;
    }

    private Set<String> collectReachableTables(
            ResolvedAnalyticalRequest base,
            SchemaSnapshot snapshot,
            SchemaGraphService.SchemaGraph graph
    ) {
        Set<String> seeds = new LinkedHashSet<>();
        for (var m : base.measures()) {
            if (m.table() != null && !m.table().isBlank()) seeds.add(m.table().toLowerCase(Locale.ROOT));
        }
        for (var d : base.dimensions()) {
            if (d.table() != null && !d.table().isBlank()) seeds.add(d.table().toLowerCase(Locale.ROOT));
        }
        if (graph != null && !seeds.isEmpty()) {
            return graph.reachableTables(seeds, 2);
        }
        if (snapshot != null && snapshot.foreignKeys() != null) {
            Set<String> reachable = new LinkedHashSet<>(seeds);
            for (var fk : snapshot.foreignKeys()) {
                String src = fk.sourceTable() == null ? "" : fk.sourceTable().toLowerCase(Locale.ROOT);
                String tgt = fk.targetTable() == null ? "" : fk.targetTable().toLowerCase(Locale.ROOT);
                if (seeds.contains(src) && !tgt.isBlank()) reachable.add(tgt);
                if (seeds.contains(tgt) && !src.isBlank()) reachable.add(src);
            }
            return reachable;
        }
        return seeds;
    }

    private Integer parseTopN(JsonNode topNode) {
        if (topNode == null || topNode.isNull()) return null;
        if (topNode.isIntegralNumber() && topNode.canConvertToInt()) {
            int parsed = topNode.intValue();
            return (parsed >= 1 && parsed <= 10000) ? parsed : null;
        }
        if (topNode.isTextual()) {
            try {
                int parsed = Integer.parseInt(topNode.asText().trim());
                return (parsed >= 1 && parsed <= 10000) ? parsed : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private String firstNonBlankText(JsonNode node, String... keys) {
        for (String key : keys) {
            String val = optionalText(node, key);
            if (val != null) return val;
        }
        return null;
    }

    private boolean shouldFastPath(ResolvedAnalyticalRequest base) {
        if (!skipWhenResolved || base.dimensions().isEmpty() || base.measures().isEmpty() || !base.unresolvedConcepts().isEmpty()) {
            return false;
        }
        String q = base.originalQuestion() == null ? "" : base.originalQuestion().toLowerCase(Locale.ROOT);
        for (String hint : COMPLEX_INTENT_HINTS) {
            if (q.contains(hint)) return false;
        }
        return true;
    }

    private String normalizeDirection(String raw) {
        if (raw == null || raw.isBlank()) return "DESC";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return ("ASC".equals(upper) || "DESC".equals(upper)) ? upper : "DESC";
    }

    private void addDimensionBinding(
            ResolvedAnalyticalRequest.Binding binding,
            List<ResolvedAnalyticalRequest.Binding> enrichedDimensions,
            Set<String> dimensions,
            Set<String> allKnown
    ) {
        boolean duplicate = enrichedDimensions.stream().anyMatch(existing ->
                Objects.equals(existing.table(), binding.table()) && Objects.equals(existing.column(), binding.column()));
        if (!duplicate) enrichedDimensions.add(binding);
        String normTerm = normalize(binding.businessTerm());
        if (!normTerm.isBlank()) {
            dimensions.add(normTerm);
            allKnown.add(normTerm);
        }
    }

    private boolean isTemporalWord(String candidate) {
        return singularTokens(normalize(candidate)).stream().anyMatch(TIME_WORDS::contains);
    }

    private String resolveTerm(Set<String> knownNormalizedTerms, String candidate) {
        String norm = normalize(candidate);
        if (norm.isBlank() || knownNormalizedTerms.isEmpty()) return null;
        if (knownNormalizedTerms.contains(norm)) return norm;
        Set<String> candidateTokens = singularTokens(norm);
        if (candidateTokens.isEmpty()) return null;
        String bestMatch = null;
        int bestScore = 0;
        for (String known : knownNormalizedTerms) {
            Set<String> knownTokens = singularTokens(known);
            if (knownTokens.containsAll(candidateTokens) || candidateTokens.containsAll(knownTokens)) {
                int overlap = (int) candidateTokens.stream().filter(knownTokens::contains).count();
                if (overlap > bestScore) {
                    bestScore = overlap;
                    bestMatch = known;
                }
            }
        }
        return bestMatch;
    }

    private Set<String> singularTokens(String normalized) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : normalized.split("\\s+")) {
            if (raw.isBlank()) continue;
            if (raw.endsWith("ies") && raw.length() > 4) out.add(raw.substring(0, raw.length() - 3) + "y");
            else if (raw.endsWith("s") && !raw.endsWith("ss") && raw.length() > 3) out.add(raw.substring(0, raw.length() - 1));
            else out.add(raw);
        }
        return out;
    }

    private String cleanJson(String response) {
        return response.trim().replaceFirst("(?is)^```(?:json)?\\s*", "").replaceFirst("(?s)\\s*```$", "").trim();
    }

    private String normalize(String value) {
        if (value == null) return "";
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    private String optionalText(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull() || !value.isTextual()) return null;
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private JsonNode array(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull() || !value.isArray()) return mapper.createArrayNode();
        return value;
    }
}