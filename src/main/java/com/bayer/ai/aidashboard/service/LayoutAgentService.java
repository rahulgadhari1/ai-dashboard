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
public class LayoutAgentService {

    private final ChatClient chatClient;
    private final ObjectMapper mapper;
    private final VisualizationDecisionEngine visualizationDecisionEngine;

    private static final Set<String> CHARTS = Set.of(
            "MULTI_LINE_CHART", "LINE_CHART", "AREA_CHART", "BAR_CHART", "STACKED_BAR",
            "PIE_CHART", "DONUT_CHART", "SCATTER_PLOT", "BUBBLE_CHART", "HEATMAP",
            "TREEMAP", "FUNNEL_CHART", "WATERFALL_CHART"
    );

    private static final Set<String> SINGLE_MEASURE_CHARTS = Set.of(
            "PIE_CHART", "DONUT_CHART", "HEATMAP", "TREEMAP", "FUNNEL_CHART", "WATERFALL_CHART"
    );

    private static final Set<String> TREND_CHARTS = Set.of(
            "MULTI_LINE_CHART", "LINE_CHART", "AREA_CHART"
    );

    private static final Set<String> RATIO_OR_RATE_TOKENS = Set.of(
            "rate", "ratio", "ctr", "roas", "roi", "pct", "percent", "share", "contribution"
    );

    private static final Set<String> CONTRIBUTION_QUESTION_TOKENS = Set.of(
            "contribution", "share", "breakdown", "composition", "split", "proportion"
    );

    public DashboardLayout generateLayout(String question, DashboardSummary summary) {
        log.info("Generating dashboard layout for question='{}'", question);
        List<String> recommended = toStringList(
                visualizationDecisionEngine.recommendCharts(question, summary)
        );
        log.debug("Recommended charts for question='{}': {}", question, recommended);

        DashboardLayout layout;
        try {
            String layoutPrompt = "Return only dashboard JSON with title and widgets. Use dataSource tableData, exact column names (plain strings), and widget types "
                    + CHARTS + " or TABLE/KPI_CARD. Do not include a filters array on widgets because filtering is already applied in SQL. "
                    + "Do not sum ratio/rate columns (ctr, conversion_rate, roas, roi) in KPI_CARDs or mix them on the same bar axis as large currency totals. Dataset metadata: "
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
                        normalizeWidgetAxes(w);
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
            layout.setWidgets(new ArrayList<>());
        }

        if (layout.getWidgets() == null) {
            layout.setWidgets(new ArrayList<>());
        }

        List<ColumnMetadata> cols = summary == null || summary.getColumns() == null
                ? Collections.emptyList()
                : summary.getColumns();
        List<String> measures = new ArrayList<>();
        List<String> shareMeasures = new ArrayList<>();
        List<String> dims = new ArrayList<>();
        List<String> allColNames = new ArrayList<>();
        String time = null;

        for (ColumnMetadata col : cols) {
            if (col == null || col.getName() == null) {
                continue;
            }
            String colName = col.getName();
            allColNames.add(colName);
            if (ColumnSemanticRules.isMeasure(col)) {
                measures.add(colName);
            } else if (isNumericColumn(col) && isRatioOrRateField(colName)) {
                shareMeasures.add(colName);
            }
            if ("DIMENSION".equalsIgnoreCase(col.getRole()) || "TIME".equalsIgnoreCase(col.getRole())) {
                dims.add(colName);
            }
            if (time == null && ColumnSemanticRules.isTimeDimension(col)) {
                time = colName;
            }
        }

        List<String> additiveMeasures = measures.stream()
                .filter(m -> !ColumnSemanticRules.isNonAdditive(m) && !isRatioOrRateField(m))
                .toList();

        List<String> plottableMeasures = !additiveMeasures.isEmpty()
                ? additiveMeasures
                : (!measures.isEmpty() ? measures : shareMeasures);

        boolean contributionIntent = isContributionContext(question, summary);
        boolean singleRowResult = summary != null && summary.getRowCount() <= 1;

        log.debug("Layout metadata resolved: measures={}, shareMeasures={}, additiveMeasures={}, dims={}, time={}, contributionIntent={}",
                measures, shareMeasures, additiveMeasures, dims, time, contributionIntent);

        List<WidgetDefinition> valid = new ArrayList<>();
        for (WidgetDefinition w : layout.getWidgets()) {
            if (w == null || w.getType() == null) {
                continue;
            }
            String type = w.getType().toUpperCase(Locale.ROOT);
            w.setType(type);
            w.setDataSource("tableData");

            if ("KPI_CARD".equals(type)) {
                String matchedMeasure = matchField(w.getValueField(), measures);
                if (matchedMeasure == null) {
                    log.debug("Dropping KPI_CARD with unknown valueField='{}'", w.getValueField());
                    continue;
                }
                w.setValueField(matchedMeasure);
                if (w.getAggregation() == null) {
                    w.setAggregation(isRatioOrRateField(matchedMeasure) ? "AVG" : "SUM");
                }
                if (ColumnSemanticRules.isNonAdditive(w.getValueField()) && "SUM".equals(w.getAggregation())) {
                    log.debug("Dropping KPI_CARD with non-additive SUM on '{}'", w.getValueField());
                    continue;
                }
                if (isRatioOrRateField(w.getValueField()) && "SUM".equals(w.getAggregation())) {
                    w.setAggregation("AVG");
                }
            } else if ("TABLE".equals(type)) {
                if (w.getColumns() == null || w.getColumns().isEmpty()) {
                    w.setColumns(new ArrayList<>(allColNames));
                } else {
                    List<String> filtered = new ArrayList<>();
                    for (String c : w.getColumns()) {
                        String matched = matchField(c, allColNames);
                        if (matched != null && !filtered.contains(matched)) {
                            filtered.add(matched);
                        }
                    }
                    w.setColumns(filtered);
                }
            } else if (CHARTS.contains(type)) {
                if (singleRowResult && "TREEMAP".equals(type)) {
                    log.debug("Skipping redundant single-row TREEMAP widget");
                    continue;
                }
                List<String> chartMeasures = resolveChartMeasures(type, contributionIntent, additiveMeasures, measures, shareMeasures);
                if (!configureChart(w, question, chartMeasures, dims, time)) {
                    log.debug("Dropping invalid chart widget of type='{}'", type);
                    continue;
                }
            } else {
                log.debug("Dropping unsupported widget type='{}'", type);
                continue;
            }

            if (w.getTitle() == null || w.getTitle().isBlank()) {
                w.setTitle("KPI_CARD".equals(type) && w.getValueField() != null
                        ? prettyName(w.getValueField())
                        : type.replace('_', ' '));
            }
            valid.add(w);
        }

        layout.setWidgets(valid);

        boolean hasChart = valid.stream().anyMatch(w -> CHARTS.contains(w.getType()));
        if (!hasChart) {
            List<String> fallbackOrder = new ArrayList<>();
            if (contributionIntent && !shareMeasures.isEmpty() && !dims.isEmpty()) {
                fallbackOrder.add("DONUT_CHART");
                fallbackOrder.add("PIE_CHART");
            }
            for (String type : recommended) {
                String upper = type.toUpperCase(Locale.ROOT);
                if (CHARTS.contains(upper) && !fallbackOrder.contains(upper)) {
                    fallbackOrder.add(upper);
                }
            }

            for (String upper : fallbackOrder) {
                WidgetDefinition w = new WidgetDefinition();
                w.setType(upper);
                w.setTitle(upper.replace('_', ' '));
                w.setDataSource("tableData");
                List<String> chartMeasures = resolveChartMeasures(upper, contributionIntent, additiveMeasures, measures, shareMeasures);
                if (configureChart(w, question, chartMeasures, dims, time)) {
                    valid.add(w);
                    log.info("Added fallback chart widget of type='{}'", upper);
                    break;
                }
            }
        }

        int kpiAdded = 0;
        for (String m : additiveMeasures) {
            if (kpiAdded >= 3) {
                break;
            }
            boolean exists = valid.stream()
                    .anyMatch(w -> "KPI_CARD".equals(w.getType()) && m.equals(w.getValueField()));
            if (!exists) {
                WidgetDefinition w = new WidgetDefinition();
                w.setType("KPI_CARD");
                w.setTitle(prettyName(m));
                w.setDataSource("tableData");
                w.setValueField(m);
                w.setAggregation("SUM");
                w.setMetric("TOTAL");
                valid.add(w);
                kpiAdded++;
            }
        }

        boolean hasTable = valid.stream().anyMatch(w -> "TABLE".equals(w.getType()));
        if (!hasTable) {
            WidgetDefinition w = new WidgetDefinition();
            w.setType("TABLE");
            w.setTitle("Detailed Data");
            w.setDataSource("tableData");
            w.setColumns(new ArrayList<>(allColNames));
            valid.add(w);
        }

        valid.sort(Comparator.comparingInt(w ->
                "KPI_CARD".equals(w.getType()) ? 0 : CHARTS.contains(w.getType()) ? 1 : 2
        ));

        int idx = 1;
        for (WidgetDefinition w : valid) {
            w.setWidgetId("widget_" + (idx++));
        }

        log.info("Completed layout generation for question='{}' with {} valid widget(s) (plottableMeasures={})",
                question, valid.size(), plottableMeasures);
        return layout;
    }

    private String prettyName(String column) {
        if (column == null || column.isBlank()) {
            return "Metric";
        }
        String spaced = column.replace('_', ' ').trim();
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private List<String> resolveChartMeasures(
            String chartType,
            boolean contributionIntent,
            List<String> additiveMeasures,
            List<String> measures,
            List<String> shareMeasures
    ) {
        if (!additiveMeasures.isEmpty()) {
            return additiveMeasures;
        }
        if ((contributionIntent || SINGLE_MEASURE_CHARTS.contains(chartType)) && !shareMeasures.isEmpty()) {
            return shareMeasures;
        }
        return measures.isEmpty() ? shareMeasures : measures;
    }

    private boolean isNumericColumn(ColumnMetadata col) {
        String type = col.getType();
        if (type == null) {
            return false;
        }
        String upper = type.toUpperCase(Locale.ROOT);
        return upper.contains("NUM") || upper.contains("INT") || upper.contains("DEC")
                || upper.contains("FLOAT") || upper.contains("DOUBLE") || upper.contains("REAL");
    }

    private boolean isContributionContext(String question, DashboardSummary summary) {
        if (summary != null && summary.getBusinessIntent() != null) {
            String intent = String.valueOf(summary.getBusinessIntent()).toUpperCase(Locale.ROOT);
            if (intent.contains("CONTRIBUTION") || intent.contains("SHARE")) {
                return true;
            }
        }
        if (question == null || question.isBlank()) {
            return false;
        }
        String lower = question.toLowerCase(Locale.ROOT);
        for (String token : CONTRIBUTION_QUESTION_TOKENS) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private boolean isRatioOrRateField(String fieldName) {
        if (fieldName == null || fieldName.isBlank()) {
            return false;
        }
        String lower = fieldName.toLowerCase(Locale.ROOT);
        for (String token : RATIO_OR_RATE_TOKENS) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private void normalizeWidgetAxes(ObjectNode w) {
        if (w.path("yAxis").isTextual()) {
            ArrayNode a = mapper.createArrayNode();
            a.add(w.path("yAxis").asText());
            w.set("yAxis", a);
        } else if (!w.has("yAxis") || w.path("yAxis").isNull()) {
            String measureField = firstText(w, "measure", "metric", "yField", "valueField");
            if (measureField != null) {
                ArrayNode a = mapper.createArrayNode();
                a.add(measureField);
                w.set("yAxis", a);
            }
        }

        if (!w.has("xAxis") || w.path("xAxis").isNull() || w.path("xAxis").asText().isBlank()) {
            String dimField = firstText(w, "dimension", "category", "xField", "groupBy");
            if (dimField != null) {
                w.put("xAxis", dimField);
            }
        }
    }

    private String firstText(ObjectNode node, String... keys) {
        for (String key : keys) {
            JsonNode v = node.get(key);
            if (v != null && v.isTextual() && !v.asText().isBlank()) {
                return v.asText().trim();
            }
        }
        return null;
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

    private boolean configureChart(
            WidgetDefinition w,
            String question,
            List<String> measures,
            List<String> dims,
            String time
    ) {
        String type = w.getType();
        if ("SCATTER_PLOT".equals(type) || "BUBBLE_CHART".equals(type)) {
            int requiredY = "BUBBLE_CHART".equals(type) ? 2 : 1;
            if (measures.size() < requiredY + 1) {
                return false;
            }
            String x = matchField(w.getXAxis(), measures);
            if (x == null) {
                x = measures.get(0);
            }
            final String xMeasure = x;
            List<String> y = new ArrayList<>();
            if (w.getYAxis() != null) {
                for (String raw : w.getYAxis()) {
                    String m = matchField(raw, measures);
                    if (m != null && !m.equals(xMeasure) && !y.contains(m)) {
                        y.add(m);
                    }
                }
            }
            for (String m : measures) {
                if (!m.equals(xMeasure) && !y.contains(m) && y.size() < requiredY) {
                    y.add(m);
                }
            }
            if (y.size() < requiredY) {
                return false;
            }
            w.setXAxis(xMeasure);
            w.setYAxis(y);
            w.setSeriesField(null);
            return true;
        }

        if (measures.isEmpty() || dims.isEmpty()) {
            return false;
        }

        boolean trend = TREND_CHARTS.contains(type);
        if (trend && time == null) {
            return false;
        }

        String x = matchField(w.getXAxis(), dims);
        if (x == null) {
            x = trend ? time : dims.get(0);
        }
        w.setXAxis(x);

        List<String> y = new ArrayList<>();
        if (w.getYAxis() != null) {
            for (String raw : w.getYAxis()) {
                String m = matchField(raw, measures);
                if (m != null && !y.contains(m)) {
                    y.add(m);
                }
            }
        }

        if (y.isEmpty()) {
            String titleMatch = choose(w.getTitle(), measures);
            String questionMatch = choose(question, measures);
            String fallback = titleMatch != null ? titleMatch : (questionMatch != null ? questionMatch : measures.get(0));
            y.add(fallback);
        }

        if (SINGLE_MEASURE_CHARTS.contains(type)) {
            y = List.of(y.get(0));
        }

        final String xDim = x;
        String series = matchField(w.getSeriesField(), dims);
        if (series != null && series.equals(xDim)) {
            series = null;
        }
        if (series == null && (trend || "STACKED_BAR".equals(type))) {
            List<String> others = dims.stream().filter(d -> !d.equals(xDim)).toList();
            series = choose(w.getTitle(), others);
            if (series == null) {
                series = choose(question, others);
            }
            if (series == null && others.size() == 1) {
                series = others.get(0);
            }
        }

        if ("HEATMAP".equals(type) && series == null) {
            for (String d : dims) {
                if (!d.equals(xDim)) {
                    series = d;
                    break;
                }
            }
            if (series == null) {
                return false;
            }
        }

        if (SINGLE_MEASURE_CHARTS.contains(type)) {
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

    private String matchField(String candidate, List<String> allowed) {
        if (candidate == null || candidate.isBlank() || allowed == null || allowed.isEmpty()) {
            return null;
        }
        String trimmed = candidate.trim();
        for (String field : allowed) {
            if (field.equalsIgnoreCase(trimmed)) {
                return field;
            }
        }
        return null;
    }

    private List<String> toStringList(List<?> raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (item != null) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    private String choose(String prompt, List<String> fields) {
        if (prompt == null || fields == null || fields.isEmpty()) {
            return null;
        }
        String q = " " + prompt.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ") + " ";
        String best = null;
        int max = 0;
        for (String f : fields) {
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