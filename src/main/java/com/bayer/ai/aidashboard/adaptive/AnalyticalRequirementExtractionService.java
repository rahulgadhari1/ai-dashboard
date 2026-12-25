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
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class AnalyticalRequirementExtractionService {
    private final ChatClient chatClient;
    private final ObjectMapper mapper;

    public record Requirements(List<String> dimensions, List<String> measures, List<String> calculations) {
        public Requirements {
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            calculations = List.copyOf(calculations);
        }
    }

    public Requirements extract(String question, List<String> approvedTerms) {
        if (question == null || question.isBlank()) throw new IllegalArgumentException("Question required");
        String response = chatClient.prompt().system("""
                Extract ALL requested analytical output concepts from the user's question.
                Return ONLY JSON with exactly three arrays of strings:
                {"dimensions":[],"measures":[],"calculations":[]}
                dimensions: requested grouping or identifying attributes.
                measures: directly reported numeric quantities, including conditional and windowed quantities.
                calculations: explicitly requested derived formulas, rates, differences, ratios and scores.
                A concept can appear in measures OR calculations, never both.
                Do not treat analytical instructions (build, compare, show, scorecard, report),
                source/table names, or broad analysis titles as requested measures or calculations.
                Do not treat an ordinary physical measure as a derived calculation.
                A calculation requires an explicitly requested computed numeric output.
                If uncertain whether a phrase is an output, omit it rather than inventing a formula.
                Preserve user terminology. Include every requested concept, even if it is not in the catalog.
                Do NOT invent business definitions, formulas, source columns or joins.
                Approved catalog terms for reference (not a restriction):
                %s
                """.formatted(String.join(", ", approvedTerms)))
                .user(question).call().content();
        if (response == null || response.isBlank()) throw new IllegalStateException("Empty requirement extraction");
        try {
            String cleaned = response.strip().replaceFirst("(?is)^```(?:json)?\\s*", "")
                    .replaceFirst("(?s)\\s*```$", "");
            JsonNode node = mapper.readTree(cleaned);
            if (node == null || !node.isObject()) throw new IllegalArgumentException("Invalid requirement JSON");
            return new Requirements(read(node, "dimensions"), read(node, "measures"), read(node, "calculations"));
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot verify analytical requirements", ex);
        }
    }

    private List<String> read(JsonNode root, String key) {
        JsonNode array = root.get(key);
        if (array == null || !array.isArray() || array.size() > 50)
            throw new IllegalArgumentException("Missing or oversized requirements array: " + key);
        Set<String> unique = new LinkedHashSet<>();
        for (JsonNode item : array) {
            if (!item.isTextual() || item.asText().isBlank() || item.asText().length() > 160)
                throw new IllegalArgumentException("Invalid requirement: " + key);
            unique.add(item.asText().trim());
        }
        return new ArrayList<>(unique);
    }
}
