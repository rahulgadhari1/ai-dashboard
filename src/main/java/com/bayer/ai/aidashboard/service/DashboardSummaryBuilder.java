package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
public class DashboardSummaryBuilder {
    private final SqlColumnLineageService lineageService;

    public DashboardSummary build(QueryIntent intent, List<Map<String,Object>> data) {
        return build(intent, data, null);
    }
    public DashboardSummary build(QueryIntent intent, List<Map<String,Object>> data, String sql) {
        List<ColumnMetadata> columns = buildColumns(data, sql);
        boolean time = columns.stream().anyMatch(c -> "TIME".equals(c.getRole()));
        long measures = columns.stream().filter(c -> "MEASURE".equals(c.getRole())).count();
        List<String> visuals = new ArrayList<>();
        if (intent == QueryIntent.TREND && time && measures > 0) {
            visuals.add("LINE_CHART"); visuals.add("AREA_CHART");
        } else if (intent == QueryIntent.COMPARISON || intent == QueryIntent.TOP_N) {
            if (measures >= 2) visuals.add("SCATTER_PLOT");
            if (measures > 0) visuals.add("BAR_CHART");
        } else if (intent == QueryIntent.DISTRIBUTION || intent == QueryIntent.CONTRIBUTION) {
            if (measures > 0) { visuals.add("DONUT_CHART"); visuals.add("BAR_CHART"); }
        }
        visuals.add("TABLE");
        return DashboardSummary.builder().rowCount(data == null ? 0 : data.size())
                .businessIntent(intent == null ? "ANALYTICS" : intent.name())
                .datasetType(time ? "TIME_SERIES" : "TABULAR")
                .columns(columns).recommendedVisuals(visuals).build();
    }
    private List<ColumnMetadata> buildColumns(List<Map<String,Object>> data, String sql) {
        if (data == null || data.isEmpty()) return List.of();
        Map<String, SqlColumnLineageService.SemanticRole> lineage = lineageService.classify(sql);
        Set<String> names = new LinkedHashSet<>();
        for (Map<String,Object> row : data) if (row != null) names.addAll(row.keySet());
        List<ColumnMetadata> result = new ArrayList<>();
        for (String name : names) {
            Object sample = null;
            for (Map<String,Object> row : data) if (row != null && row.get(name) != null) { sample = row.get(name); break; }
            String type = type(sample);
            String role = role(name, type, lineage.get(name.toLowerCase(Locale.ROOT)));
            result.add(ColumnMetadata.builder().name(name).type(type).role(role).build());
        }
        return result;
    }
    private String type(Object value) {
        if (value instanceof Number) return "NUMBER";
        if (value instanceof Boolean) return "BOOLEAN";
        if (value instanceof java.util.Date || value instanceof LocalDate || value instanceof LocalDateTime
                || value instanceof OffsetDateTime || value instanceof Instant) return "DATE";
        return "STRING";
    }
    private String role(String name, String type, SqlColumnLineageService.SemanticRole lineage) {
        if (lineage == SqlColumnLineageService.SemanticRole.IDENTIFIER) return "IDENTIFIER";
        if (lineage == SqlColumnLineageService.SemanticRole.NON_ADDITIVE) return "RANKING";
        if ("DATE".equals(type)) return "TIME";
        if ("BOOLEAN".equals(type)) return "FLAG";
        String n = name.toLowerCase(Locale.ROOT);
        if (n.equals("id") || n.endsWith("_id") || n.endsWith("_key") || n.endsWith("_uuid")) return "IDENTIFIER";
        if (n.contains("flag") || n.startsWith("is_") || n.endsWith("_indicator")) return "FLAG";
        if (n.contains("quartile") || n.endsWith("_rank") || n.endsWith("_half") || n.contains("percentile")
                || n.endsWith("_bucket")) return "RANKING";
        if ("NUMBER".equals(type)) return "MEASURE";
        return "DIMENSION";
    }
}
