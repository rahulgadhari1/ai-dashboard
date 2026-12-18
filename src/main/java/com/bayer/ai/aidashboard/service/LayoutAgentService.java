package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class LayoutAgentService {
    private final ChatClient chatClient;
    private final ObjectMapper mapper;
    private final VisualizationDecisionEngine visualizationDecisionEngine;

    private static final Set<String> CHARTS = Set.of(
            "MULTI_LINE_CHART", "LINE_CHART", "AREA_CHART", "BAR_CHART", "STACKED_BAR",
            "PIE_CHART", "DONUT_CHART", "SCATTER_PLOT", "BUBBLE_CHART", "HEATMAP",
            "TREEMAP", "FUNNEL_CHART", "WATERFALL_CHART"
    );

    public DashboardLayout generateLayout(String question, DashboardSummary summary) {
        log.info("Generating dashboard layout for question='{}'", question);
        List recommended = visualizationDecisionEngine.recommendCharts(question, summary);
        log.debug("Recommended charts for question='{}': {}", question, recommended);

        DashboardLayout layout;
        try {
            String layoutPrompt = "Return only dashboard JSON with title and widgets. Use dataSource tableData, exact column names (plain strings), and widget types "
                    + CHARTS + " or TABLE/KPI_CARD. Do not include a filters array on widgets because filtering is already applied in SQL. Dataset metadata: "
                    + mapper.writeValueAsString(summary)
                    + ". Question: " + question
                    + ". Recommendations: " + recommended;

            log.info("Sending UI layout prompt to LLM for question='{}'", question);
            log.debug("UI layout LLM prompt:\n{}", layoutPrompt);

            String response = chatClient.prompt().user(layoutPrompt).call().content();

            log.info("Received UI layout response from LLM for question='{}', length={}",
                    question, response == null ? 0 : response.length());
            log.debug("UI layout LLM raw response:\n{}", response);

            int start = response == null ? -1 : response.indexOf('{');
            int end = response == null ? -1 : response.lastIndexOf('}');
            if (start < 0 || end <= start) {
                throw new IllegalArgumentException("No JSON object in layout response");
            }
            String json = response.substring(start, end + 1);
            JsonNode root = mapper.readTree(json);
            JsonNode widgets = root.path("widgets");
            if (widgets.isArray()) {
                for (JsonNode node : widgets) {
                    if (node instanceof ObjectNode w) {
                        w.put("dataSource", "tableData");
                        w.remove("filters");
                        if (w.path("yAxis").isTextual()) {
                            ArrayNode a = mapper.createArrayNode();
                            a.add(w.path("yAxis").asText());
                            w.set("yAxis", a);
                        }
                        if (w.has("columns")) {
                            w.set("columns", sanitizeColumnsNode(w.get("columns")));
                        }
                    }
                }
            }
            layout = mapper.treeToValue(root, DashboardLayout.class);
            log.debug("Parsed LLM layout with {} raw widget(s) for question='{}'",
                    layout != null && layout.getWidgets() != null ? layout.getWidgets().size() : 0, question);
        } catch (Exception ex) {
            log.warn("Failed to parse LLM layout for question='{}', using fallback layout: {}", question, ex.getMessage());
            layout = new DashboardLayout();
            layout.setTitle("Analytics Dashboard");
            layout.setWidgets(new ArrayList());
        }

        if (layout.getWidgets() == null) {
            layout.setWidgets(new ArrayList());
        }

        List cols = summary == null || summary.getColumns() == null ? Collections.emptyList() : summary.getColumns();
        List measures = new ArrayList();
        List dims = new ArrayList();
        String time = null;

        for (Object item : cols) {
            if (item instanceof ColumnMetadata col) {
                if (ColumnSemanticRules.isMeasure(col)) {
                    measures.add(col.getName());
                }
                if ("DIMENSION".equalsIgnoreCase(col.getRole()) || "TIME".equalsIgnoreCase(col.getRole())) {
                    dims.add(col.getName());
                }
                if (time == null && ColumnSemanticRules.isTimeDimension(col)) {
                    time = col.getName();
                }
            }
        }

        log.debug("Layout metadata resolved: measures={}, dims={}, time={}", measures, dims, time);

        List valid = new ArrayList();
        for (Object wObj : layout.getWidgets()) {
            if (!(wObj instanceof WidgetDefinition w) || w.getType() == null) {
                continue;
            }
            String type = w.getType().toUpperCase(Locale.ROOT);
            w.setType(type);
            w.setDataSource("tableData");

            if ("KPI_CARD".equals(type)) {
                if (!measures.contains(w.getValueField())) {
                    log.debug("Dropping KPI_CARD with unknown valueField='{}'", w.getValueField());
                    continue;
                }
                if (w.getAggregation() == null) {
                    w.setAggregation("SUM");
                }
                if (ColumnSemanticRules.isNonAdditive(w.getValueField()) && "SUM".equals(w.getAggregation())) {
                    log.debug("Dropping KPI_CARD with non-additive SUM on '{}'", w.getValueField());
                    continue;
                }
            } else if ("TABLE".equals(type)) {
                List allColNames = new ArrayList();
                for (Object item : cols) {
                    if (item instanceof ColumnMetadata col) {
                        allColNames.add(col.getName());
                    }
                }
                if (w.getColumns() == null || w.getColumns().isEmpty()) {
                    w.setColumns(allColNames);
                } else {
                    List filtered = new ArrayList();
                    for (Object c : w.getColumns()) {
                        if (allColNames.contains(c)) {
                            filtered.add(c);
                        }
                    }
                    w.setColumns(filtered);
                }
            } else if (CHARTS.contains(type)) {
                if (!configureChart(w, question, measures, dims, time)) {
                    log.debug("Dropping invalid chart widget of type='{}'", type);
                    continue;
                }
            } else {
                log.debug("Dropping unsupported widget type='{}'", type);
                continue;
            }

            if (w.getTitle() == null || w.getTitle().isBlank()) {
                w.setTitle(type.replace('_', ' '));
            }
            valid.add(w);
        }

        layout.setWidgets(valid);

        boolean hasChart = false;
        for (Object item : valid) {
            if (item instanceof WidgetDefinition w && CHARTS.contains(w.getType())) {
                hasChart = true;
                break;
            }
        }

        if (!hasChart) {
            for (Object recObj : recommended) {
                String type = String.valueOf(recObj).toUpperCase(Locale.ROOT);
                if (!CHARTS.contains(type)) {
                    continue;
                }
                WidgetDefinition w = new WidgetDefinition();
                w.setType(type);
                w.setTitle(type.replace('_', ' '));
                w.setDataSource("tableData");
                if (configureChart(w, question, measures, dims, time)) {
                    valid.add(w);
                    log.info("Added fallback chart widget of type='{}'", type);
                    break;
                }
            }
        }

        int kpiAdded = 0;
        for (Object mObj : measures) {
            String m = String.valueOf(mObj);
            if (ColumnSemanticRules.isNonAdditive(m)) {
                continue;
            }
            if (kpiAdded >= 3) {
                break;
            }
            boolean exists = false;
            for (Object item : valid) {
                if (item instanceof WidgetDefinition w && "KPI_CARD".equals(w.getType()) && m.equals(w.getValueField())) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                WidgetDefinition w = new WidgetDefinition();
                w.setType("KPI_CARD");
                w.setTitle(m.replace('_', ' '));
                w.setDataSource("tableData");
                w.setValueField(m);
                w.setAggregation("SUM");
                w.setMetric("TOTAL");
                valid.add(w);
                kpiAdded++;
            }
        }

        boolean hasTable = false;
        for (Object item : valid) {
            if (item instanceof WidgetDefinition w && "TABLE".equals(w.getType())) {
                hasTable = true;
                break;
            }
        }
        if (!hasTable) {
            List allColNames = new ArrayList();
            for (Object item : cols) {
                if (item instanceof ColumnMetadata col) {
                    allColNames.add(col.getName());
                }
            }
            WidgetDefinition w = new WidgetDefinition();
            w.setType("TABLE");
            w.setTitle("Detailed Data");
            w.setDataSource("tableData");
            w.setColumns(allColNames);
            valid.add(w);
        }

        valid.sort(Comparator.comparingInt(item -> {
            WidgetDefinition w = (WidgetDefinition) item;
            return "KPI_CARD".equals(w.getType()) ? 0 : CHARTS.contains(w.getType()) ? 1 : 2;
        }));

        int idx = 1;
        for (Object item : valid) {
            ((WidgetDefinition) item).setWidgetId("widget_" + (idx++));
        }

        log.info("Completed layout generation for question='{}' with {} valid widget(s)", question, valid.size());
        return layout;
    }

    private ArrayNode sanitizeColumnsNode(JsonNode columnsNode) {
        ArrayNode sanitized = mapper.createArrayNode();
        if (columnsNode == null || !columnsNode.isArray()) {
            return sanitized;
        }
        for (JsonNode colNode : columnsNode) {
            if (colNode.isTextual()) {
                sanitized.add(colNode.asText());
            } else if (colNode.isObject()) {
                for (String key : List.of("name", "field", "column", "key", "id")) {
                    if (colNode.has(key) && colNode.get(key).isTextual()) {
                        sanitized.add(colNode.get(key).asText());
                        break;
                    }
                }
            }
        }
        return sanitized;
    }

    private boolean configureChart(WidgetDefinition w, String question, List measures, List dims, String time) {
        String type = w.getType();
        if ("SCATTER_PLOT".equals(type) || "BUBBLE_CHART".equals(type)) {
            int n = "BUBBLE_CHART".equals(type) ? 3 : 2;
            if (measures.size() < n) {
                return false;
            }
            String x = measures.contains(w.getXAxis()) ? w.getXAxis() : String.valueOf(measures.get(0));
            List y = new ArrayList();
            if (w.getYAxis() != null) {
                for (Object mObj : w.getYAxis()) {
                    String m = String.valueOf(mObj);
                    if (measures.contains(m) && !m.equals(x) && !y.contains(m)) {
                        y.add(m);
                    }
                }
            }
            for (Object mObj : measures) {
                String m = String.valueOf(mObj);
                if (!m.equals(x) && !y.contains(m) && y.size() < n - 1) {
                    y.add(m);
                }
            }
            if (y.size() < n - 1) {
                return false;
            }
            w.setXAxis(x);
            w.setYAxis(y);
            w.setSeriesField(null);
            return true;
        }

        if (measures.isEmpty() || dims.isEmpty()) {
            return false;
        }

        boolean trend = "MULTI_LINE_CHART".equals(type) || "LINE_CHART".equals(type) || "AREA_CHART".equals(type);
        if (trend && time == null) {
            return false;
        }

        String x = dims.contains(w.getXAxis()) ? w.getXAxis() : (trend ? time : String.valueOf(dims.get(0)));
        w.setXAxis(x);

        String preferredMeasure = choose(question, measures);
        String measure = preferredMeasure != null ? preferredMeasure : String.valueOf(measures.get(0));

        List y = new ArrayList();
        if (preferredMeasure != null) {
            y.add(preferredMeasure);
        }
        if (w.getYAxis() != null) {
            for (Object mObj : w.getYAxis()) {
                String m = String.valueOf(mObj);
                if (measures.contains(m) && !y.contains(m)) {
                    y.add(m);
                }
            }
        }
        if (y.isEmpty() || trend) {
            y = new ArrayList(List.of(measure));
        }

        if (Set.of("PIE_CHART", "DONUT_CHART", "HEATMAP", "TREEMAP", "FUNNEL_CHART", "WATERFALL_CHART").contains(type)) {
            y = new ArrayList(List.of(y.get(0)));
        }

        String series = dims.contains(w.getSeriesField()) && !x.equals(w.getSeriesField()) ? w.getSeriesField() : null;
        if (series == null && (trend || "STACKED_BAR".equals(type))) {
            List others = new ArrayList();
            for (Object dObj : dims) {
                String d = String.valueOf(dObj);
                if (!d.equals(x)) {
                    others.add(d);
                }
            }
            series = choose(question, others);
            if (series == null && others.size() == 1) {
                series = String.valueOf(others.get(0));
            }
        }

        if ("HEATMAP".equals(type) && series == null) {
            for (Object dObj : dims) {
                String d = String.valueOf(dObj);
                if (!d.equals(x)) {
                    series = d;
                    break;
                }
            }
        }
        if ("HEATMAP".equals(type) && series == null) {
            return false;
        }

        if (Set.of("PIE_CHART", "DONUT_CHART", "TREEMAP", "FUNNEL_CHART", "WATERFALL_CHART").contains(type)) {
            series = null;
        }

        if (("LINE_CHART".equals(type) || "MULTI_LINE_CHART".equals(type)) && series != null) {
            w.setType("MULTI_LINE_CHART");
        }

        w.setYAxis(y);
        w.setSeriesField(series);
        log.debug("Configured chart widget type='{}', xAxis='{}', yAxis={}, seriesField='{}'",
                w.getType(), w.getXAxis(), w.getYAxis(), w.getSeriesField());
        return true;
    }

    private String choose(String prompt, List fields) {
        if (prompt == null || fields == null || fields.isEmpty()) {
            return null;
        }
        String q = " " + prompt.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ") + " ";
        String best = null;
        int max = 0;
        for (Object fObj : fields) {
            String f = String.valueOf(fObj);
            int score = 0;
            for (String token : f.toLowerCase(Locale.ROOT).split("_")) {
                if (token.length() < 4 || Set.of("total", "amount", "count", "name").contains(token)) {
                    continue;
                }
                if (q.contains(" " + token + " ") || q.contains(" " + token + "s ")) {
                    score++;
                }
            }
            if (score > max) {
                max = score;
                best = f;
            }
        }
        return best;
    }
}