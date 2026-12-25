package com.bayer.ai.aidashboard.adaptive;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Generates reviewable candidates; never grants approval or executes generated SQL. */
@Service
@Slf4j
public class GenericExpressionBootstrapService {

    private final ChatClient chat;
    private final ObjectMapper mapper;
    private final GenericExpressionDefinitionRepository repository;
    private final SemanticDefinitionRepository semanticDefinitions;
    private final SchemaKnowledgeService knowledge;

    @Value("${dashboard.semantic.expression-bootstrap.max-proposals-per-request:8}")
    private int maxProposals;

    public GenericExpressionBootstrapService(
            ChatClient chat,
            ObjectMapper mapper,
            GenericExpressionDefinitionRepository repository,
            SemanticDefinitionRepository semanticDefinitions,
            SchemaKnowledgeService knowledge
    ) {
        this.chat = chat;
        this.mapper = mapper;
        this.repository = repository;
        this.semanticDefinitions = semanticDefinitions;
        this.knowledge = knowledge;
    }

    public record Result(int inserted, int existing, Map<String, String> rejected) {}

    public Result propose(String connectionId, String fingerprint, Collection<String> requestedTerms) {
        SchemaSnapshot snapshot = knowledge.current(connectionId);
        if (!snapshot.fingerprint().equals(fingerprint)) {
            throw new IllegalArgumentException("Stale schema fingerprint");
        }

        var definitions = semanticDefinitions.approved(connectionId, fingerprint);
        Map<String, SemanticDefinitionRepository.Definition> approvedMeasures = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();

        for (var d : definitions) {
            if (!"MEASURE".equalsIgnoreCase(d.kind()) || d.term() == null) {
                continue;
            }
            String key = normalize(d.term());
            if (ambiguous.contains(key)) {
                continue;
            }
            if (approvedMeasures.containsKey(key)) {
                approvedMeasures.remove(key);
                ambiguous.add(key);
                continue;
            }
            boolean valid = snapshot.tables().stream().anyMatch(t ->
                    Objects.equals(t.schema(), d.schema())
                            && Objects.equals(t.name(), d.table())
                            && t.columns() != null
                            && t.columns().stream().anyMatch(c -> Objects.equals(c.name(), d.column())));
            if (valid) {
                approvedMeasures.put(key, d);
            }
        }

        Set<String> boundTerms = new LinkedHashSet<>(approvedMeasures.keySet());
        if (boundTerms.isEmpty()) {
            Map<String, String> missing = new LinkedHashMap<>();
            for (String term : requestedTerms) {
                String cleanTerm = AnalyticalRequirementExtractionService.sanitizeConceptTerm(term);
                if (!cleanTerm.isBlank()) {
                    missing.put(cleanTerm, "No approved physical measures for current schema fingerprint");
                }
            }
            return new Result(0, 0, Map.copyOf(missing));
        }

        Map<String, String> rejected = new LinkedHashMap<>();
        int inserted = 0;
        int existing = 0;
        int attempted = 0;

        Set<String> dedupedTerms = new LinkedHashSet<>();
        for (String rawTerm : requestedTerms) {
            String cleanTerm = AnalyticalRequirementExtractionService.sanitizeConceptTerm(rawTerm);
            if (!cleanTerm.isBlank() && cleanTerm.length() <= 255) {
                dedupedTerms.add(cleanTerm);
            }
        }

        for (String term : dedupedTerms) {
            if (attempted++ >= Math.max(1, Math.min(maxProposals, 30))) {
                break;
            }
            if (repository.exists(connectionId, fingerprint, term)) {
                existing++;
                continue;
            }
            try {
                AnalyticalExpression candidate = generateCandidate(term, approvedMeasures.values());
                AnalyticalExpression normalizedExpr = new AnalyticalExpression(
                        term,
                        candidate.operator(),
                        candidate.operands(),
                        candidate.bindingTerm(),
                        candidate.literal(),
                        sanitizePredicate(candidate.predicateTerm())
                );
                normalizedExpr.requireApprovedBindings(boundTerms);
                validateTree(normalizedExpr, 0);

                if (repository.propose(connectionId, fingerprint, term, normalizedExpr)) {
                    inserted++;
                } else {
                    existing++;
                }
            } catch (RuntimeException ex) {
                rejected.put(term, ex.getMessage());
                log.warn("Expression candidate rejected for term='{}': {}", term, ex.getMessage());
            }
        }
        return new Result(inserted, existing, Map.copyOf(rejected));
    }

    private String sanitizePredicate(String predicateTerm) {
        if (predicateTerm == null || predicateTerm.isBlank()) {
            return null;
        }
        String trimmed = predicateTerm.trim();
        if ("false".equalsIgnoreCase(trimmed) || "true".equalsIgnoreCase(trimmed)) {
            throw new IllegalArgumentException("Unapproved predicate: " + trimmed);
        }
        return trimmed;
    }

    private AnalyticalExpression generateCandidate(
            String term,
            Collection<SemanticDefinitionRepository.Definition> measures
    ) {
        String catalog = measures.stream()
                .map(d -> d.term() + " (" + d.schema() + "." + d.table() + "." + d.column() + ")")
                .collect(Collectors.joining("\n"));

        String response = chat.prompt()
                .system("""
                        Propose ONE candidate analytical expression tree for review. Never approve it.
                        Return JSON ONLY, matching fields: term,operator,operands,bindingTerm,literal,predicateTerm.
                        Operator must be REFERENCE, LITERAL, SUM, COUNT, COUNT_DISTINCT, AVG, MIN, MAX,
                        ADD, SUBTRACT, MULTIPLY, or DIVIDE. No conditional or window operators.
                        REFERENCE bindingTerm must be EXACTLY one approved measure term below.
                        Set predicateTerm to null. Use numeric literals only; no SQL, no joins.
                        If formula semantics are ambiguous or require filters/windows, return UNRESOLVED.
                        Approved measure catalog:
                        %s
                        """.formatted(catalog))
                .user("Requested calculation: " + term)
                .call()
                .content();

        if (response == null || response.isBlank() || response.strip().equalsIgnoreCase("UNRESOLVED")) {
            throw new IllegalArgumentException("Formula requires human definition");
        }

        String clean = extractJsonObject(response);
        try {
            return mapper.readValue(clean, AnalyticalExpression.class);
        } catch (Exception ex) {
            log.debug("Unparseable expression candidate JSON for term='{}': {}", term, response);
            throw new IllegalArgumentException("Invalid candidate JSON", ex);
        }
    }

    private String extractJsonObject(String raw) {
        String clean = raw.strip()
                .replaceFirst("(?is)^```(?:json)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .trim();
        int start = clean.indexOf('{');
        int end = clean.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return clean.substring(start, end + 1);
        }
        return clean;
    }

    private void validateTree(AnalyticalExpression e, int depth) {
        if (depth > 16) {
            throw new IllegalArgumentException("Expression too deep");
        }
        if (Set.of(
                AnalyticalExpression.Operator.CONDITIONAL_SUM,
                AnalyticalExpression.Operator.FILTER,
                AnalyticalExpression.Operator.WINDOW_AGGREGATE
        ).contains(e.operator())) {
            throw new IllegalArgumentException("Operator needs separately verified predicate/time contract");
        }
        if (e.operator() == AnalyticalExpression.Operator.LITERAL
                && (e.literal() == null || !e.literal().matches("-?[0-9]+(?:\\.[0-9]+)?"))) {
            throw new IllegalArgumentException("Non-numeric literal");
        }
        for (var child : e.operands()) {
            validateTree(child, depth + 1);
        }
    }

    private String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }
}