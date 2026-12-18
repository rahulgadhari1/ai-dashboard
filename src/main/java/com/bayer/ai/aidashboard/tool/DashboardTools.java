package com.bayer.ai.aidashboard.tool;

import com.bayer.ai.aidashboard.model.ChartSeries;
import com.bayer.ai.aidashboard.model.ChartType;
import com.bayer.ai.aidashboard.model.DashboardDecision;
import com.bayer.ai.aidashboard.model.VisualizationDecision;
import com.bayer.ai.aidashboard.model.Widget;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class DashboardTools {

    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("MMM yyyy");

    public List<Widget> generateWidgets(
            List<Map<String, Object>> data,
            VisualizationDecision decision) {

        Widget widget = new Widget();

        if (data == null || data.isEmpty()) {

            widget.setType("table");
            widget.setTitle("No Data");
            widget.setChartType("table");
            widget.setTableData(Collections.emptyList());

            return List.of(widget);
        }

        switch (decision.getWidgetType()) {

            case "card" ->
                    buildCardWidget(
                            widget,
                            data.get(0),
                            decision);

            case "chart" ->
                    buildChartWidget(
                            widget,
                            data,
                            decision);

            default ->
                    buildTableWidget(
                            widget,
                            data);
        }

        return List.of(widget);
    }

    private void buildCardWidget(
            Widget widget,
            Map<String, Object> row,
            VisualizationDecision decision) {

        String metric =
                decision.getMetricColumns().get(0);

        widget.setType("card");

        widget.setTitle(
                toTitle(metric));

        widget.setValue(
                formatValue(
                        metric,
                        row.get(metric)));
    }

    private void buildTableWidget(
            Widget widget,
            List<Map<String, Object>> data) {

        widget.setType("table");
        widget.setTitle("Results");
        widget.setChartType("table");
        widget.setTableData(data);

        if (!data.isEmpty()) {

            widget.setColumns(
                    new ArrayList<>(
                            data.get(0).keySet()));
        }
    }

    private void buildChartWidget(
            Widget widget,
            List<Map<String, Object>> data,
            VisualizationDecision decision) {

        widget.setType("chart");
        widget.setTitle("Analysis");
        widget.setChartType(
                decision.getChartType());

        widget.setLabels(
                extractLabels(
                        data,
                        decision));

        if (decision.isGroupedCategoryChart()) {

            widget.setSeries(
                    extractGroupedSeries(
                            data,
                            decision));

            return;
        }

        if (decision.isMultiSeries()) {

            widget.setSeries(
                    extractSeries(
                            data,
                            decision));

            return;
        }

        widget.setValues(
                extractSingleMetric(
                        data,
                        decision));
    }

    /**
     * Main visualization builder used by AgentService
     */
    public Widget buildVisualization(
            DashboardDecision decision,
            List<Map<String, Object>> data) {

        Widget widget = new Widget();

        if (data == null || data.isEmpty()) {

            widget.setType("table");
            widget.setTitle("No Data");
            widget.setChartType("table");
            widget.setTableData(Collections.emptyList());

            return widget;
        }

        ChartType chartType =
                decision.getChartType();

        /*
         * TABLE
         */
        if (chartType == ChartType.TABLE) {

            widget.setType("table");
            widget.setTitle("Results");
            widget.setChartType("table");
            widget.setTableData(data);

            widget.setColumns(
                    new ArrayList<>(
                            data.get(0).keySet()));

            return widget;
        }

        /*
         * KPI
         */
        if (chartType == ChartType.KPI) {

            widget.setType("card");
            widget.setTitle("KPI");

            Object value =
                    data.get(0)
                            .values()
                            .iterator()
                            .next();

            widget.setValue(
                    String.valueOf(value));

            return widget;
        }

        /*
         * CHARTS
         */
        widget.setType("chart");
        widget.setTitle("Analysis");

        widget.setChartType(
                chartType.name()
                        .toLowerCase());

        Map<String, Object> firstRow =
                data.get(0);

        /*
         * MULTI-SERIES GROUPED CHART (e.g., month + brand_name + total_sales)
         */
        if (firstRow.size() == 3) {

            String labelColumn = null;
            String seriesColumn = null;
            String metricColumn = null;

            for (Map.Entry<String, Object> entry :
                    firstRow.entrySet()) {

                if (entry.getValue() instanceof Number) {

                    metricColumn =
                            entry.getKey();

                } else if (isDateColumn(
                        entry.getKey(),
                        entry.getValue())) {

                    labelColumn =
                            entry.getKey();

                } else if (seriesColumn == null) {

                    seriesColumn =
                            entry.getKey();
                } else if (labelColumn == null) {

                    labelColumn =
                            entry.getKey();
                }
            }

            if (labelColumn != null
                    && seriesColumn != null
                    && metricColumn != null) {

                Set<String> labels =
                        new LinkedHashSet<>();

                Set<String> seriesNames =
                        new LinkedHashSet<>();

                Map<String, Map<String, Double>> matrix =
                        new LinkedHashMap<>();

                for (Map<String, Object> row : data) {

                    String label =
                            formatLabel(
                                    row.get(labelColumn));

                    String series =
                            String.valueOf(
                                    row.get(seriesColumn));

                    Object rawMetric =
                            row.get(metricColumn);

                    double value =
                            rawMetric instanceof Number number
                                    ? number.doubleValue()
                                    : 0D;

                    labels.add(label);
                    seriesNames.add(series);

                    matrix.computeIfAbsent(
                                    series,
                                    k -> new LinkedHashMap<>())
                            .put(
                                    label,
                                    value);
                }

                List<String> labelList =
                        new ArrayList<>(labels);

                List<ChartSeries> seriesList =
                        new ArrayList<>();

                for (String series :
                        seriesNames) {

                    ChartSeries chartSeries =
                            new ChartSeries();

                    chartSeries.setName(series);

                    List<Double> values =
                            new ArrayList<>();

                    for (String label : labelList) {

                        values.add(
                                matrix.get(series)
                                        .getOrDefault(
                                                label,
                                                0D));
                    }

                    chartSeries.setValues(values);

                    seriesList.add(chartSeries);
                }

                widget.setLabels(labelList);
                widget.setSeries(seriesList);

                return widget;
            }
        }

        String labelColumn = null;
        String metricColumn = null;

        for (Map.Entry<String, Object> entry :
                firstRow.entrySet()) {

            if (labelColumn == null) {

                labelColumn =
                        entry.getKey();

                continue;
            }

            if (entry.getValue() instanceof Number) {

                metricColumn =
                        entry.getKey();

                break;
            }
        }

        if (labelColumn != null) {

            List<String> labels =
                    new ArrayList<>();

            for (Map<String, Object> row : data) {

                labels.add(
                        formatLabel(
                                row.get(labelColumn)));
            }

            widget.setLabels(labels);
        }

        if (metricColumn != null) {

            List<Double> values =
                    new ArrayList<>();

            for (Map<String, Object> row : data) {

                Object value =
                        row.get(metricColumn);

                if (value instanceof Number number) {

                    values.add(
                            number.doubleValue());

                } else {

                    values.add(0D);
                }
            }

            widget.setValues(values);
        }

        return widget;
    }

    private boolean isDateColumn(
            String columnName,
            Object value) {

        if (value instanceof Date
                || value instanceof Temporal) {
            return true;
        }

        if (columnName == null) {
            return false;
        }

        String lower =
                columnName.toLowerCase();

        return lower.contains("date")
                || lower.contains("month")
                || lower.contains("year")
                || lower.contains("quarter")
                || lower.contains("week")
                || lower.contains("day")
                || lower.contains("period");
    }

    private String formatLabel(
            Object value) {

        if (value == null) {
            return "";
        }

        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime()
                    .format(DATE_FORMAT);
        }

        if (value instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate()
                    .format(DATE_FORMAT);
        }

        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime
                    .atZoneSameInstant(ZoneId.systemDefault())
                    .format(DATE_FORMAT);
        }

        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.format(DATE_FORMAT);
        }

        if (value instanceof LocalDate localDate) {
            return localDate.format(DATE_FORMAT);
        }

        return String.valueOf(value);
    }

    private List<String> extractLabels(
            List<Map<String, Object>> data,
            VisualizationDecision decision) {

        String labelColumn =
                decision.getLabelColumn();

        if (labelColumn == null) {
            return Collections.emptyList();
        }

        Set<String> labels =
                new LinkedHashSet<>();

        for (Map<String, Object> row : data) {

            Object value =
                    row.get(labelColumn);

            if (value == null) {
                continue;
            }

            labels.add(
                    formatLabel(value));
        }

        return new ArrayList<>(labels);
    }

    private List<Double> extractSingleMetric(
            List<Map<String, Object>> data,
            VisualizationDecision decision) {

        List<Double> values =
                new ArrayList<>();

        String metricColumn =
                decision.getMetricColumns().get(0);

        for (Map<String, Object> row : data) {

            Object value =
                    row.get(metricColumn);

            if (value instanceof Number number) {

                values.add(
                        number.doubleValue());

            } else {

                values.add(0D);
            }
        }

        return values;
    }

    private List<ChartSeries> extractSeries(
            List<Map<String, Object>> data,
            VisualizationDecision decision) {

        List<ChartSeries> result =
                new ArrayList<>();

        for (String metric :
                decision.getMetricColumns()) {

            ChartSeries series =
                    new ChartSeries();

            series.setName(
                    toTitle(metric));

            List<Double> values =
                    new ArrayList<>();

            for (Map<String, Object> row : data) {

                Object value =
                        row.get(metric);

                if (value instanceof Number number) {

                    values.add(
                            number.doubleValue());

                } else {

                    values.add(0D);
                }
            }

            series.setValues(values);

            result.add(series);
        }

        return result;
    }

    private List<ChartSeries> extractGroupedSeries(
            List<Map<String, Object>> data,
            VisualizationDecision decision) {

        String labelColumn =
                decision.getLabelColumn();

        String seriesColumn =
                decision.getSeriesColumn();

        String metricColumn =
                decision.getMetricColumns().get(0);

        Set<String> labels =
                new LinkedHashSet<>();

        Set<String> seriesNames =
                new LinkedHashSet<>();

        Map<String, Map<String, Double>> matrix =
                new LinkedHashMap<>();

        for (Map<String, Object> row : data) {

            String label =
                    formatLabel(
                            row.get(labelColumn));

            String series =
                    String.valueOf(
                            row.get(seriesColumn));

            double value =
                    ((Number) row.get(metricColumn))
                            .doubleValue();

            labels.add(label);
            seriesNames.add(series);

            matrix.computeIfAbsent(
                            series,
                            k -> new LinkedHashMap<>())
                    .put(
                            label,
                            value);
        }

        List<ChartSeries> result =
                new ArrayList<>();

        for (String series :
                seriesNames) {

            ChartSeries chartSeries =
                    new ChartSeries();

            chartSeries.setName(series);

            List<Double> values =
                    new ArrayList<>();

            for (String label : labels) {

                values.add(
                        matrix.get(series)
                                .getOrDefault(
                                        label,
                                        0D));
            }

            chartSeries.setValues(values);

            result.add(chartSeries);
        }

        return result;
    }

    private String formatValue(
            String column,
            Object value) {

        if (!(value instanceof Number number)) {

            return String.valueOf(value);
        }

        String lower =
                column.toLowerCase();

        if (lower.contains("percentage")
                || lower.contains("pct")
                || lower.contains("share")
                || lower.contains("contribution")) {

            return String.format(
                    "%.2f%%",
                    number.doubleValue());
        }

        if (lower.contains("sales")
                || lower.contains("revenue")
                || lower.contains("amount")
                || lower.contains("cost")
                || lower.contains("profit")) {

            return NumberFormat
                    .getCurrencyInstance(
                            new Locale("en", "IN"))
                    .format(
                            number.doubleValue());
        }

        if (number.doubleValue() % 1 == 0) {

            return String.format(
                    "%,.0f",
                    number.doubleValue());
        }

        return String.format(
                "%,.2f",
                number.doubleValue());
    }

    private String toTitle(
            String value) {

        StringBuilder sb =
                new StringBuilder();

        String[] parts =
                value.replace("_", " ")
                        .split("\s+");

        for (String part : parts) {

            if (part.isBlank()) {
                continue;
            }

            sb.append(
                            Character.toUpperCase(
                                    part.charAt(0)))
                    .append(
                            part.substring(1))
                    .append(" ");
        }

        return sb.toString().trim();
    }
}