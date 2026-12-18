package com.bayer.ai.aidashboard.adaptive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class StructuredAnalyticalIntentService {

    private static final Set<String> TIME_WORDS = Set.of(
            "time", "date", "month", "monthly", "year", "yearly",
            "quarter", "quarterly", "week", "weekly", "day", "daily", "period"
    );

    private final ChatClient chatClient;
    private final ObjectMapper mapper;
    private final SchemaKnowledgeService knowledge;
    private final SemanticDefinitionRepository definitions;

    public ResolvedAnalyticalRequest enrich(ResolvedAnalyticalRequest base) {

        Objects.requireNonNull(base, "Resolved request cannot be null");

        if (base.needsClarification()) {
            log.info("Skipping structured intent enrichment because base request already requires clarification. connection={}",
                    base.connectionId());
            return base;
        }

        List<ResolvedAnalyticalRequest.Binding> enrichedDimensions = new ArrayList<>(base.dimensions());
        List<String> knownDimensionTerms = new ArrayList<>();
        List<String> knownMeasureTerms = new ArrayList<>();

        for (var binding : enrichedDimensions) {
            if (binding.businessTerm() != null && !binding.businessTerm().isBlank()) {
                knownDimensionTerms.add(binding.businessTerm());
            }
        }
        for (var binding : base.measures()) {
            if (binding.businessTerm() != null && !binding.businessTerm().isBlank()) {
                knownMeasureTerms.add(binding.businessTerm());
            }
        }
        for (var calculation : base.calculations()) {
            if (calculation.businessTerm() != null && !calculation.businessTerm().isBlank()) {
                knownMeasureTerms.add(calculation.businessTerm());
            }
        }

        log.info("Enriching structured analytical intent. connection={}, dimensions={}, measures={}, question='{}'",
                base.connectionId(), knownDimensionTerms, knownMeasureTerms, base.originalQuestion());

        try {
            String response = chatClient.prompt()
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

                            Supported structures:

                            filters:
                            [
                              {
                                "dimensionTerm": "business term",
                                "operator": "EQ",
                                "literal": "value"
                              }
                            ]

                            timeRequirements:
                            [
                              {
                                "dimensionTerm": "business term",
                                "granularity": "MONTH",
                                "startInclusive": null,
                                "endExclusive": null
                              }
                            ]

                            rankings:
                            [
                              {
                                "measureTerm": "business term",
                                "direction": "DESC",
                                "partitionTerms": [],
                                "topN": null
                              }
                            ]

                            aggregationGrain:
                            ["business dimension term"]

                            sorting:
                            [
                              {
                                "conceptTerm": "business term",
                                "direction": "DESC"
                              }
                            ]

                            Allowed operators:
                            EQ, NE, GT, GE, LT, LE, IN

                            Allowed granularities:
                            DAY, WEEK, MONTH, QUARTER, YEAR, NONE

                            Allowed directions:
                            ASC, DESC

                            Important rules:
- Return all five keys.
- Use empty arrays when a requirement is absent.
- Do not invent filters, rankings, dates or sorting.
- Every dimensionTerm, measureTerm, partitionTerm, aggregationGrain entry, and sorting conceptTerm MUST use an exact term from the approved lists above whenever a matching concept exists in those lists.
- For monthly/daily/yearly/time trends, set timeRequirements granularity (e.g. MONTH) and set dimensionTerm to the matching approved date/time dimension term from the approved list above.
- Use null for unspecified dates and topN.
- Do not include explanations or Markdown.
                            """.formatted(
                            knownDimensionTerms.isEmpty() ? "(none provided)" : String.join(", ", knownDimensionTerms),
                            knownMeasureTerms.isEmpty() ? "(none provided)" : String.join(", ", knownMeasureTerms)
                    ))
                    .user(base.originalQuestion())
                    .call()
                    .content();

            log.debug("Structured intent raw LLM response for connection={}: {}",
                    base.connectionId(), response);

            if (response == null || response.isBlank()) {
                throw new IllegalArgumentException(
                        "LLM returned an empty analytical intent response"
                );
            }

            JsonNode root = mapper.readTree(cleanJson(response));
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException(
                        "Analytical intent must be a JSON object"
                );
            }

            List<ResolvedAnalyticalRequest.FilterRequirement> filters = new ArrayList<>();
            for (JsonNode node : array(root, "filters")) {
                String operator = required(node, "operator").toUpperCase(Locale.ROOT);
                allowed(operator, "EQ", "NE", "GT", "GE", "LT", "LE", "IN");
                filters.add(new ResolvedAnalyticalRequest.FilterRequirement(
                        required(node, "dimensionTerm"),
                        operator,
                        required(node, "literal")
                ));
            }

            List<ResolvedAnalyticalRequest.TimeRequirement> times = new ArrayList<>();
            for (JsonNode node : array(root, "timeRequirements")) {
                String granularity = required(node, "granularity").toUpperCase(Locale.ROOT);
                allowed(granularity, "DAY", "WEEK", "MONTH", "QUARTER", "YEAR", "NONE");
                times.add(new ResolvedAnalyticalRequest.TimeRequirement(
                        required(node, "dimensionTerm"),
                        granularity,
                        optional(node, "startInclusive"),
                        optional(node, "endExclusive")
                ));
            }

            List<ResolvedAnalyticalRequest.RankingRequirement> rankings = new ArrayList<>();
            for (JsonNode node : array(root, "rankings")) {
                String direction = required(node, "direction").toUpperCase(Locale.ROOT);
                allowed(direction, "ASC", "DESC");

                List<String> partitions = new ArrayList<>();
                for (JsonNode partition : array(node, "partitionTerms")) {
                    if (!partition.isTextual() || partition.asText().isBlank()) {
                        throw new IllegalArgumentException("Invalid ranking partition term");
                    }
                    partitions.add(partition.asText());
                }

                JsonNode topNode = node.get("topN");
                Integer topN = null;
                if (topNode != null && !topNode.isNull()) {
                    if (!topNode.isIntegralNumber() || !topNode.canConvertToInt()) {
                        throw new IllegalArgumentException("topN must be an integer");
                    }
                    topN = topNode.intValue();
                    if (topN < 1 || topN > 10000) {
                        throw new IllegalArgumentException("topN must be between 1 and 10000");
                    }
                }

                rankings.add(new ResolvedAnalyticalRequest.RankingRequirement(
                        required(node, "measureTerm"),
                        direction,
                        partitions,
                        topN
                ));
            }

            List<String> grain = new ArrayList<>();
            for (JsonNode node : array(root, "aggregationGrain")) {
                if (!node.isTextual() || node.asText().isBlank()) {
                    throw new IllegalArgumentException("Invalid aggregation grain");
                }
                grain.add(node.asText());
            }

            List<ResolvedAnalyticalRequest.SortRequirement> sorting = new ArrayList<>();
            for (JsonNode node : array(root, "sorting")) {
                String direction = required(node, "direction").toUpperCase(Locale.ROOT);
                allowed(direction, "ASC", "DESC");
                sorting.add(new ResolvedAnalyticalRequest.SortRequirement(
                        required(node, "conceptTerm"),
                        direction
                ));
            }

            Set<String> dimensions = new LinkedHashSet<>();
            Set<String> measures = new LinkedHashSet<>();

            for (var binding : enrichedDimensions) {
                String norm = normalize(binding.businessTerm());
                if (!norm.isBlank()) dimensions.add(norm);
            }
            for (var binding : base.measures()) {
                String norm = normalize(binding.businessTerm());
                if (!norm.isBlank()) measures.add(norm);
            }
            for (var calculation : base.calculations()) {
                String norm = normalize(calculation.businessTerm());
                if (!norm.isBlank()) measures.add(norm);
            }

            Set<String> allKnown = new LinkedHashSet<>();
            allKnown.addAll(dimensions);
            allKnown.addAll(measures);

            List<String> missing = new ArrayList<>(base.unresolvedConcepts());
            Set<String> resolvedTemporalTerms = new LinkedHashSet<>();

            List<ResolvedAnalyticalRequest.FilterRequirement> resolvedFilters = new ArrayList<>();
            for (var filter : filters) {
                String matched = resolveTerm(dimensions, filter.dimensionTerm());
                if (matched == null) {
                    ResolvedAnalyticalRequest.Binding fallbackBinding =
                            resolveFilterDimensionFromCatalogOrSnapshot(base, filter.dimensionTerm());
                    if (fallbackBinding != null) {
                        enrichedDimensions.add(fallbackBinding);
                        String normTerm = normalize(fallbackBinding.businessTerm());
                        dimensions.add(normTerm);
                        allKnown.add(normTerm);
                        matched = normTerm;
                        log.info("Auto-bound filter dimension '{}' -> {}.{} ({})",
                                filter.dimensionTerm(), fallbackBinding.table(),
                                fallbackBinding.column(), fallbackBinding.businessTerm());
                    }
                }
                if (matched == null) {
                    log.warn("Unbound filter dimension '{}'", filter.dimensionTerm());
                    missing.add("Unbound concept: " + filter.dimensionTerm());
                } else {
                    resolvedFilters.add(new ResolvedAnalyticalRequest.FilterRequirement(
                            matched, filter.operator(), filter.literal()
                    ));
                }
            }

            List<ResolvedAnalyticalRequest.TimeRequirement> resolvedTimes = new ArrayList<>();
            for (var time : times) {
                String matched = resolveTerm(dimensions, time.dimensionTerm());
                if (matched == null && isTemporalWord(time.dimensionTerm())) {
                    matched = normalize(time.dimensionTerm());
                    resolvedTemporalTerms.add(matched);
                    log.info("Accepting temporal requirement '{}' with granularity={} as time dimension",
                            matched, time.granularity());
                }
                if (matched == null) {
                    log.warn("Unbound time dimension '{}'", time.dimensionTerm());
                    missing.add("Unbound concept: " + time.dimensionTerm());
                } else {
                    resolvedTimes.add(new ResolvedAnalyticalRequest.TimeRequirement(
                            matched, time.granularity(), time.startInclusive(), time.endExclusive()
                    ));
                }
            }

            List<ResolvedAnalyticalRequest.RankingRequirement> resolvedRankings = new ArrayList<>();
            for (var ranking : rankings) {
                String matchedMeasure = resolveTerm(measures, ranking.measureTerm());
                if (matchedMeasure == null) {
                    log.warn("Unbound ranking measure '{}'", ranking.measureTerm());
                    missing.add("Unbound concept: " + ranking.measureTerm());
                }
                List<String> resolvedPartitions = new ArrayList<>();
                for (String partition : ranking.partitionTerms()) {
                    String matchedPart = resolveTerm(dimensions, partition);
                    if (matchedPart == null) {
                        log.warn("Unbound ranking partition '{}'", partition);
                        missing.add("Unbound concept: " + partition);
                    } else {
                        resolvedPartitions.add(matchedPart);
                    }
                }
                resolvedRankings.add(new ResolvedAnalyticalRequest.RankingRequirement(
                        matchedMeasure != null ? matchedMeasure : ranking.measureTerm(),
                        ranking.direction(),
                        resolvedPartitions,
                        ranking.topN()
                ));
            }

            List<String> resolvedGrain = new ArrayList<>();
            for (String term : grain) {
                String matched = resolveTerm(dimensions, term);
                if (matched == null && isTemporalWord(term) && resolvedTemporalTerms.contains(normalize(term))) {
                    matched = normalize(term);
                }
                if (matched == null) {
                    log.warn("Unbound aggregation grain term '{}'", term);
                    missing.add("Unbound concept: " + term);
                } else {
                    resolvedGrain.add(matched);
                }
            }

            Set<String> sortableTerms = new LinkedHashSet<>(allKnown);
            sortableTerms.addAll(resolvedTemporalTerms);

            List<ResolvedAnalyticalRequest.SortRequirement> resolvedSorting = new ArrayList<>();
            for (var sort : sorting) {
                String matched = resolveTerm(sortableTerms, sort.conceptTerm());
                if (matched == null && isTemporalWord(sort.conceptTerm()) && !resolvedTemporalTerms.isEmpty()) {
                    matched = resolvedTemporalTerms.iterator().next();
                }
                if (matched == null) {
                    log.warn("Unbound sort concept '{}'", sort.conceptTerm());
                    missing.add("Unbound sort concept: " + sort.conceptTerm());
                } else {
                    resolvedSorting.add(new ResolvedAnalyticalRequest.SortRequirement(
                            matched, sort.direction()
                    ));
                }
            }

            if (!missing.isEmpty()) {
                log.warn("Structured analytical intent incomplete for connection={}: {}",
                        base.connectionId(), missing);
                return new ResolvedAnalyticalRequest(
                        base.connectionId(),
                        base.schemaFingerprint(),
                        base.originalQuestion(),
                        enrichedDimensions,
                        base.measures(),
                        base.calculations(),
                        missing,
                        true,
                        "Unresolved analytical requirements: "
                                + String.join("; ", missing),
                        resolvedFilters,
                        resolvedTimes,
                        resolvedRankings,
                        resolvedGrain,
                        resolvedSorting
                );
            }

            log.info("Structured analytical intent resolved for connection={}: grain={}, times={}, filters={}, rankings={}, sorting={}",
                    base.connectionId(), resolvedGrain, resolvedTimes, resolvedFilters, resolvedRankings, resolvedSorting);

            return new ResolvedAnalyticalRequest(
                    base.connectionId(),
                    base.schemaFingerprint(),
                    base.originalQuestion(),
                    enrichedDimensions,
                    base.measures(),
                    base.calculations(),
                    List.of(),
                    false,
                    null,
                    resolvedFilters,
                    resolvedTimes,
                    resolvedRankings,
                    resolvedGrain,
                    resolvedSorting
            );

        } catch (Exception ex) {

            log.error(
                    "Structured analytical intent extraction failed: {}: {}",
                    ex.getClass().getName(),
                    ex.getMessage(),
                    ex
            );

            return new ResolvedAnalyticalRequest(
                    base.connectionId(),
                    base.schemaFingerprint(),
                    base.originalQuestion(),
                    enrichedDimensions,
                    base.measures(),
                    base.calculations(),
                    List.of(
                            "Intent extraction failed: "
                                    + ex.getClass().getSimpleName()
                                    + ": " + ex.getMessage()
                    ),
                    true,
                    "Unable to verify all analytical requirements"
            );
        }
    }

    private ResolvedAnalyticalRequest.Binding resolveFilterDimensionFromCatalogOrSnapshot(
            ResolvedAnalyticalRequest base,
            String candidateTerm
    ) {
        if (knowledge == null || definitions == null) {
            return null;
        }
        SchemaSnapshot snapshot = knowledge.current(base.connectionId());
        if (snapshot == null) {
            return null;
        }

        Set<String> measureTables = new LinkedHashSet<>();
        for (var m : base.measures()) {
            if (m.table() != null) {
                measureTables.add(m.table().toLowerCase(Locale.ROOT));
            }
        }
        Set<String> reachableTables = new LinkedHashSet<>(measureTables);
        if (snapshot.foreignKeys() != null) {
            for (var fk : snapshot.foreignKeys()) {
                String src = fk.sourceTable() == null ? "" : fk.sourceTable().toLowerCase(Locale.ROOT);
                String tgt = fk.targetTable() == null ? "" : fk.targetTable().toLowerCase(Locale.ROOT);
                if (measureTables.contains(src) && !tgt.isBlank()) {
                    reachableTables.add(tgt);
                }
            }
        }

        Set<String> candidateTokens = singularTokens(normalize(candidateTerm));
        if (candidateTokens.isEmpty()) {
            return null;
        }

        List<SemanticDefinitionRepository.Definition> approved =
                definitions.approved(base.connectionId(), base.schemaFingerprint());
        if (approved != null) {
            List<SemanticDefinitionRepository.Definition> matchingDefs = new ArrayList<>();
            for (var def : approved) {
                if (!"DIMENSION".equalsIgnoreCase(def.kind())) {
                    continue;
                }
                Set<String> termTokens = singularTokens(normalize(def.term()));
                Set<String> colTokens = singularTokens(normalize(def.column()));
                if (termTokens.containsAll(candidateTokens) || colTokens.containsAll(candidateTokens)) {
                    matchingDefs.add(def);
                }
            }
            SemanticDefinitionRepository.Definition chosen = pickConnectedDefinition(matchingDefs, reachableTables);
            if (chosen != null) {
                String jdbcType = findJdbcType(snapshot, chosen.schema(), chosen.table(), chosen.column());
                return new ResolvedAnalyticalRequest.Binding(
                        chosen.term(), chosen.schema(), chosen.table(), chosen.column(),
                        jdbcType, "DIMENSION", chosen.aggregation()
                );
            }
        }

        if (snapshot.tables() != null) {
            List<ResolvedAnalyticalRequest.Binding> colCandidates = new ArrayList<>();
            for (var table : snapshot.tables()) {
                for (var col : table.columns()) {
                    String lowerCol = col.name().toLowerCase(Locale.ROOT);
                    if (lowerCol.equals("id") || lowerCol.endsWith("_id") || lowerCol.endsWith("_key")) {
                        continue;
                    }
                    Set<String> colTokens = singularTokens(normalize(col.name()));
                    if (colTokens.containsAll(candidateTokens)) {
                        colCandidates.add(new ResolvedAnalyticalRequest.Binding(
                                col.name().replace('_', ' ').trim(),
                                table.schema(), table.name(), col.name(),
                                col.jdbcType(), "DIMENSION", null
                        ));
                    }
                }
            }
            if (colCandidates.size() == 1) {
                return colCandidates.get(0);
            }
            List<ResolvedAnalyticalRequest.Binding> connected = colCandidates.stream()
                    .filter(b -> b.table() != null && reachableTables.contains(b.table().toLowerCase(Locale.ROOT)))
                    .toList();
            if (connected.size() == 1) {
                return connected.get(0);
            }
        }

        return null;
    }

    private SemanticDefinitionRepository.Definition pickConnectedDefinition(
            List<SemanticDefinitionRepository.Definition> matchingDefs,
            Set<String> reachableTables
    ) {
        if (matchingDefs.isEmpty()) {
            return null;
        }
        if (matchingDefs.size() == 1) {
            return matchingDefs.get(0);
        }
        List<SemanticDefinitionRepository.Definition> connected = matchingDefs.stream()
                .filter(d -> d.table() != null && reachableTables.contains(d.table().toLowerCase(Locale.ROOT)))
                .toList();
        return connected.size() == 1 ? connected.get(0) : null;
    }

    private String findJdbcType(SchemaSnapshot snapshot, String schema, String tableName, String colName) {
        if (snapshot.tables() == null) {
            return "VARCHAR";
        }
        return snapshot.tables().stream()
                .filter(t -> Objects.equals(t.schema(), schema) && Objects.equals(t.name(), tableName))
                .flatMap(t -> t.columns().stream())
                .filter(c -> Objects.equals(c.name(), colName))
                .map(SchemaSnapshot.ColumnInfo::jdbcType)
                .findFirst()
                .orElse("VARCHAR");
    }

    private boolean isTemporalWord(String candidate) {
        Set<String> tokens = singularTokens(normalize(candidate));
        return tokens.stream().anyMatch(TIME_WORDS::contains);
    }

    private String resolveTerm(Set<String> knownNormalizedTerms, String candidate) {
        String norm = normalize(candidate);
        if (norm.isBlank() || knownNormalizedTerms.isEmpty()) {
            return null;
        }
        if (knownNormalizedTerms.contains(norm)) {
            return norm;
        }

        Set<String> candidateTokens = singularTokens(norm);
        if (candidateTokens.isEmpty()) {
            return null;
        }

        String bestMatch = null;
        int bestScore = 0;
        for (String known : knownNormalizedTerms) {
            Set<String> knownTokens = singularTokens(known);
            if (knownTokens.isEmpty()) {
                continue;
            }
            if (knownTokens.containsAll(candidateTokens) || candidateTokens.containsAll(knownTokens)) {
                int overlap = 0;
                for (String t : candidateTokens) {
                    if (knownTokens.contains(t)) {
                        overlap++;
                    }
                }
                if (overlap > bestScore) {
                    bestScore = overlap;
                    bestMatch = known;
                }
            }
        }
        if (bestMatch != null) {
            log.debug("Matched candidate term '{}' -> '{}' via token containment", candidate, bestMatch);
            return bestMatch;
        }

        boolean isTemporalCandidate = candidateTokens.stream().anyMatch(TIME_WORDS::contains);
        if (isTemporalCandidate) {
            List<String> temporalMatches = new ArrayList<>();
            for (String known : knownNormalizedTerms) {
                Set<String> knownTokens = singularTokens(known);
                if (knownTokens.stream().anyMatch(TIME_WORDS::contains)) {
                    temporalMatches.add(known);
                }
            }
            if (temporalMatches.size() == 1) {
                log.debug("Matched temporal candidate '{}' -> '{}' via unique temporal dimension",
                        candidate, temporalMatches.get(0));
                return temporalMatches.get(0);
            }
            if (temporalMatches.size() > 1) {
                log.debug("Ambiguous temporal candidate '{}'; multiple temporal dimensions available: {}",
                        candidate, temporalMatches);
            }
        }

        log.debug("No match found for candidate term '{}' in known terms {}", candidate, knownNormalizedTerms);
        return null;
    }

    private Set<String> singularTokens(String normalized) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : normalized.split("\\s+")) {
            if (raw.isBlank()) continue;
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

    private String cleanJson(String response) {
        String json = response.trim();
        json = json.replaceFirst("(?is)^```(?:json)?\\s*", "");
        json = json.replaceFirst("(?s)\\s*```$", "");
        return json.trim();
    }

    private String normalize(String value) {
        if (value == null) {
            return "";
        }
        return value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ")
                .trim();
    }

    private void allowed(String value, String... choices) {
        if (!List.of(choices).contains(value)) {
            throw new IllegalArgumentException("Unsupported value: " + value);
        }
    }

    private String required(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null
                || !value.isTextual()
                || value.asText().isBlank()
                || value.asText().length() > 200) {
            throw new IllegalArgumentException("Invalid field: " + key);
        }
        return value.asText();
    }

    private String optional(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        return required(node, key);
    }

    private JsonNode array(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) {
            return mapper.createArrayNode();
        }
        if (!value.isArray() || value.size() > 30) {
            throw new IllegalArgumentException("Invalid array: " + key);
        }
        return value;
    }
}