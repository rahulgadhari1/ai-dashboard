package com.bayer.ai.aidashboard.adaptive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class AnalyticalRequirementExtractionService {

    private static final int MAX_ARRAY_ITEMS = 50;

    private final ChatClient chatClient;
    private final ObjectMapper mapper;

    public record Requirements(List<String> dimensions, List<String> measures, List<String> calculations) {
        public Requirements {
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            calculations = List.copyOf(calculations);
        }

        public static Requirements empty() {
            return new Requirements(List.of(), List.of(), List.of());
        }
    }

    public Requirements extract(String question, List<String> approvedTerms) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question required");
        }

        String catalog = approvedTerms == null ? "" : String.join(", ", approvedTerms);
        String response = chatClient.prompt()
                .system("""
                        Extract ALL requested analytical output concepts from the user's question.
                        Return ONLY JSON with exactly three arrays of strings:
                        {"dimensions":[],"measures":[],"calculations":[]}
                        - dimensions: requested grouping, filtering, or identifying attributes.
                        - measures: directly reported numeric quantities (base or windowed/conditional).
                        - calculations: derived metric names ONLY (e.g. "click-through rate", "conversion rate", "return on ad spend").
                        NEVER include "=" formulas or expressions inside any array item.
                        A concept can appear in measures OR calculations, never both.
                        Ignore verbs/instructions (build, compare, show, scorecard, report) and table names.
                        Preserve user terminology. Do NOT invent formulas, columns, or joins.
                        Approved catalog terms (reference only):
                        %s
                        """.formatted(catalog))
                .user(question)
                .call()
                .content();

        if (response == null || response.isBlank()) {
            log.warn("Empty requirement extraction response for question='{}'; returning empty requirements", question);
            return Requirements.empty();
        }

        try {
            String jsonPayload = extractJsonObject(stripCodeFences(response));
            JsonNode node = mapper.readTree(jsonPayload);
            if (node == null || !node.isObject()) {
                log.warn("Requirement extraction did not return a JSON object; falling back to empty requirements");
                return Requirements.empty();
            }

            List<String> dimensions = read(node, "dimensions");
            List<String> measures = read(node, "measures");
            List<String> calculations = read(node, "calculations");

            // Ensure no calculation duplicates a measure after normalization
            Set<String> measureKeys = new LinkedHashSet<>();
            for (String m : measures) {
                measureKeys.add(normalizeKey(m));
            }
            calculations = calculations.stream()
                    .filter(c -> !measureKeys.contains(normalizeKey(c)))
                    .toList();

            return new Requirements(dimensions, measures, calculations);
        } catch (Exception ex) {
            log.warn("Requirement extraction parse fallback for question='{}': {}", question, ex.getMessage());
            return Requirements.empty();
        }
    }

    private List<String> read(JsonNode root, String key) {
        JsonNode array = root.get(key);
        if (array == null || array.isNull()) {
            return List.of();
        }
        if (!array.isArray()) {
            if (array.isTextual()) {
                return collectSingleTerm(array.asText());
            }
            log.debug("Non-array requirement field '{}' ignored", key);
            return List.of();
        }

        Set<String> unique = new LinkedHashSet<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        int count = 0;
        for (JsonNode item : array) {
            if (count++ >= MAX_ARRAY_ITEMS) {
                break;
            }
            if (item == null || item.isNull() || item.isObject() || item.isArray()) {
                continue;
            }
            String sanitized = sanitizeConceptTerm(item.asText());
            if (sanitized.isBlank() || sanitized.length() > 160) {
                continue;
            }
            String normKey = normalizeKey(sanitized);
            if (!normKey.isBlank() && seenKeys.add(normKey)) {
                unique.add(sanitized);
            }
        }
        return new ArrayList<>(unique);
    }

    private List<String> collectSingleTerm(String raw) {
        String sanitized = sanitizeConceptTerm(raw);
        if (sanitized.isBlank() || sanitized.length() > 160) {
            return List.of();
        }
        return List.of(sanitized);
    }

    public static String sanitizeConceptTerm(String raw) {
        if (raw == null) {
            return "";
        }
        String term = raw.trim();
        int eqIdx = term.indexOf('=');
        if (eqIdx > 0) {
            term = term.substring(0, eqIdx).trim();
        }
        return term.replaceAll("\\s+", " ");
    }

    private String normalizeKey(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
    }

    private String stripCodeFences(String text) {
        return text.strip()
                .replaceFirst("(?is)^```(?:json)?\\s*", "")
                .replaceFirst("(?s)\\s*```$", "")
                .trim();
    }

    private String extractJsonObject(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }
}