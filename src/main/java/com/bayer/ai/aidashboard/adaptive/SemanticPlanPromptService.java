package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class SemanticPlanPromptService {

    private static final Set<String> GENERIC_QUALIFIER_WORDS = Set.of(
            "name", "title", "label", "id", "code", "key", "type", "date", "time"
    );

    public String build(ResolvedAnalyticalRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Resolved analytical request cannot be null");
        }
        if (request.needsClarification()) {
            throw new IllegalArgumentException(request.clarificationQuestion());
        }

        String dimensionBindings = request.dimensions().stream()
                .map(d -> d.businessTerm() + " -> " + formatQualifiedColumn(d))
                .distinct()
                .collect(Collectors.joining(", "));

        String measureBindings = request.measures().stream()
                .map(m -> m.businessTerm() + " -> " + formatQualifiedColumn(m)
                        + (m.aggregation() == null || m.aggregation().isBlank() ? "" : "(" + m.aggregation() + ")"))
                .distinct()
                .collect(Collectors.joining(", "));

        String filterPreferences = buildFilterColumnPreferences(request);

        return "CONNECTION: " + request.connectionId()
                + "\nSCHEMA VERSION: " + request.schemaFingerprint()
                + "\nVERIFIED DIMENSIONS: " + request.dimensions()
                + "\nBOUND DIMENSION MAPPINGS: [" + dimensionBindings + "]"
                + (filterPreferences.isBlank() ? "" : "\nFILTER_COLUMN_PREFERENCE: [" + filterPreferences + "]")
                + "\nVERIFIED MEASURES: " + request.measures()
                + "\nBOUND MEASURE MAPPINGS: [" + measureBindings + "]"
                + "\nVERIFIED CALCULATIONS: " + request.calculations()
                + "\nCALCULATION EXPRESSIONS (only approved operands): "
                + request.calculations().stream().map(ResolvedAnalyticalRequest.Calculation::asExpression).toList()
                + "\nFILTERS: " + request.filters()
                + "\nTIME: " + request.timeRequirements()
                + "\nRANKINGS: " + request.rankings()
                + "\nAGGREGATION GRAIN: " + request.aggregationGrain()
                + "\nSORTING: " + request.sorting()
                + "\nUse only verified calculation dependencies and foreign-key paths; never invent metric formulas or attribution. Use the authorized semantic bindings and schema/foreign-key relationships to build the query. "
                + "When filtering on a concept present in BOUND DIMENSION MAPPINGS, use that exact bound column rather than substituting another descriptive/name column on the same table; obey FILTER_COLUMN_PREFERENCE over sibling descriptive columns on the same table, and use case-insensitive matching (ILIKE / LOWER) for text literals. "
                + "If TIME specifies a granularity (such as DAY, WEEK, MONTH, QUARTER, or YEAR), use DATE_TRUNC('<granularity>', <date_col>) for chronological trend buckets so year and period remain distinct; do NOT use EXTRACT(...) to collapse multi-year trends into 1..12 unless the question explicitly asks for seasonality or month-of-year. "
                + "When TIME is empty, do not bucket by date/time or include time columns in SELECT or GROUP BY. "
                + "When RANKINGS is non-empty or top-N ranking is requested, aggregate measures in a CTE first, compute DENSE_RANK() or RANK() "
                + "(with PARTITION BY only when partitionTerms is non-empty) in a single ranking CTE projecting all rank aliases, and filter rank <= topN in the outer query. "
                + "When joining multiple tables across measures or dimensions, aggregate independent fact sources to their compatible grain "
                + "(including matching date/time grain when TIME is present) before joining to prevent row multiplication and join fan-out. "
                + "For contribution or share questions, compute percentage share against the overall total across rows rather than dividing a group's measure by itself. "
                + "Do not include future periods beyond the current data/period unless explicitly requested in the question.";
    }

    private String buildFilterColumnPreferences(ResolvedAnalyticalRequest request) {
        Set<String> questionTokens = tokenizeWords(request.originalQuestion());
        if (questionTokens.isEmpty() || request.dimensions().isEmpty()) {
            return "";
        }
        return request.dimensions().stream()
                .filter(d -> d.column() != null && !d.column().isBlank())
                .filter(d -> tokenizeWords(d.businessTerm()).stream()
                        .anyMatch(tok -> !GENERIC_QUALIFIER_WORDS.contains(tok) && questionTokens.contains(tok)))
                .map(d -> d.businessTerm() + " => " + formatQualifiedColumn(d))
                .distinct()
                .collect(Collectors.joining(", "));
    }

    private String formatQualifiedColumn(ResolvedAnalyticalRequest.Binding binding) {
        String schema = binding.schema() == null || binding.schema().isBlank()
                ? ""
                : binding.schema().toLowerCase(Locale.ROOT) + ".";
        String table = binding.table() == null ? "" : binding.table().toLowerCase(Locale.ROOT);
        String col = binding.column() == null ? "" : binding.column().toLowerCase(Locale.ROOT);
        return schema + table + "." + col;
    }

    private Set<String> tokenizeWords(String text) {
        if (text == null || text.isBlank()) return Set.of();
        String[] parts = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim().split("\\s+");
        Set<String> out = new LinkedHashSet<>();
        for (String p : parts) {
            if (!p.isBlank()) out.add(p);
        }
        return out;
    }
}