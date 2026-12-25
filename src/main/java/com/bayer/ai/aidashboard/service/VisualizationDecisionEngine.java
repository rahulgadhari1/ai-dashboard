package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;

@Service
@SuppressWarnings({"rawtypes", "unchecked"})
public class VisualizationDecisionEngine {

    private static final int MAX_MULTI_SERIES_CARDINALITY = 25;

    public DashboardDecision decide(String question) {
        return decide(question, Collections.emptyList());
    }

    public DashboardDecision decide(String question, List data) {
        AnalyticsIntent intent = detectIntent(question);
        boolean multiSeriesTime = isMultiSeriesTimeData(data);
        ChartType type = multiSeriesTime ? ChartType.LINE : chartFor(intent);
        String insightType = multiSeriesTime ? "MULTI_LINE_CHART" : intent.name();
        return DashboardDecision.builder()
                .intent(intent)
                .chartType(type)
                .insightType(insightType)
                .build();
    }

    public List recommendCharts(String question, DashboardSummary summary) {
        List cs = summary == null || summary.getColumns() == null ? Collections.emptyList() : summary.getColumns();
        long m = 0;
        long d = 0;
        boolean time = false;
        for (Object item : cs) {
            if (item instanceof ColumnMetadata col) {
                if (ColumnSemanticRules.isMeasure(col)) {
                    m++;
                }
                if ("DIMENSION".equalsIgnoreCase(col.getRole()) || "TIME".equalsIgnoreCase(col.getRole())) {
                    d++;
                }
                if (ColumnSemanticRules.isTimeDimension(col)) {
                    time = true;
                }
            }
        }
        AnalyticsIntent i = resolveIntent(question, summary);
        List r = new ArrayList();
        if (m == 0) {
            return List.of("TABLE");
        }
        switch (i) {
            case TREND -> {
                if (time && d >= 2) {
                    r.add("MULTI_LINE_CHART");
                    r.add("LINE_CHART");
                    r.add("AREA_CHART");
                } else if (time) {
                    r.add("LINE_CHART");
                    r.add("AREA_CHART");
                } else if (d > 0) {
                    r.add("BAR_CHART");
                }
            }
            case CORRELATION -> {
                if (m >= 3) r.add("BUBBLE_CHART");
                if (m >= 2) r.add("SCATTER_PLOT");
            }
            case CONTRIBUTION -> {
                if (d > 0) {
                    r.add("DONUT_CHART");
                    r.add("TREEMAP");
                }
            }
            case DISTRIBUTION -> {
                if (d >= 2) r.add("HEATMAP");
                if (d > 0) r.add("BAR_CHART");
            }
            case TOP_N -> {
                if (m >= 2) r.add("SCATTER_PLOT");
                if (d > 0) r.add("BAR_CHART");
            }
            case KPI -> r.add("KPI_CARD");
            case DETAIL -> r.add("TABLE");
            default -> {
                if (time && d >= 2) {
                    r.add("MULTI_LINE_CHART");
                    r.add("LINE_CHART");
                } else if (time) {
                    r.add("LINE_CHART");
                } else if (d > 0) {
                    r.add("BAR_CHART");
                } else if (m >= 2) {
                    r.add("SCATTER_PLOT");
                }
            }
        }
        if (!r.contains("TABLE")) {
            r.add("TABLE");
        }
        return r;
    }

    public String recommendPrimaryChart(String q, DashboardSummary s) {
        return String.valueOf(recommendCharts(q, s).get(0));
    }

    public AnalyticsIntent resolveIntent(String q, DashboardSummary s) {
        AnalyticsIntent i = detectIntent(q);
        if (s != null && s.getBusinessIntent() != null && (i == AnalyticsIntent.COMPARISON || i == AnalyticsIntent.DETAIL)) {
            try {
                return AnalyticsIntent.valueOf(s.getBusinessIntent().toUpperCase(Locale.ROOT));
            } catch (Exception ignored) {
            }
        }
        return i;
    }

    private boolean isMultiSeriesTimeData(List data) {
        if (data == null || data.isEmpty()) {
            return false;
        }
        Set columns = new LinkedHashSet();
        for (Object item : data) {
            if (item instanceof Map row) {
                columns.addAll(row.keySet());
            }
        }
        String timeCol = null;
        String seriesCol = null;
        boolean hasNumeric = false;

        for (Object colObj : columns) {
            String col = String.valueOf(colObj);
            Object sample = firstNonNullValue(data, col);
            if (sample == null) continue;
            String lower = col.toLowerCase(Locale.ROOT);
            if (sample instanceof Number) {
                hasNumeric = true;
            } else if (timeCol == null && (isDateLike(sample)
                    || lower.contains("month") || lower.contains("year") || lower.contains("date")
                    || lower.contains("week") || lower.contains("quarter") || lower.contains("day")
                    || lower.contains("period") || lower.contains("time"))) {
                timeCol = col;
            } else if (seriesCol == null) {
                seriesCol = col;
            }
        }

        if (timeCol == null || seriesCol == null || !hasNumeric) {
            return false;
        }

        Set distinctSeries = new LinkedHashSet();
        for (Object item : data) {
            if (item instanceof Map row && row.get(seriesCol) != null) {
                distinctSeries.add(String.valueOf(row.get(seriesCol)));
            }
        }
        return distinctSeries.size() > 1 && distinctSeries.size() <= MAX_MULTI_SERIES_CARDINALITY;
    }

    private boolean isDateLike(Object value) {
        return value instanceof Date
                || value instanceof LocalDate
                || value instanceof LocalDateTime
                || value instanceof OffsetDateTime
                || value instanceof Instant;
    }

    private Object firstNonNullValue(List data, String col) {
        for (Object item : data) {
            if (item instanceof Map row && row.get(col) != null) {
                return row.get(col);
            }
        }
        return null;
    }

    private AnalyticsIntent detectIntent(String q) {
        q = q == null ? "" : q.toLowerCase(Locale.ROOT);
        if (q.matches("(?s).*(rank|quartile|percentile|top [0-9]+).*")) return AnalyticsIntent.TOP_N;
        if (q.matches("(?s).*(trend|monthly|weekly|daily|yearly|over time).*")) return AnalyticsIntent.TREND;
        if (q.contains("contribution") || q.contains("share")) return AnalyticsIntent.CONTRIBUTION;
        if (q.contains("correlation") || q.contains("relationship between")) return AnalyticsIntent.CORRELATION;
        if (q.contains("distribution")) return AnalyticsIntent.DISTRIBUTION;
        if (q.startsWith("total ")) return AnalyticsIntent.KPI;
        return AnalyticsIntent.COMPARISON;
    }

    private ChartType chartFor(AnalyticsIntent i) {
        return switch (i) {
            case TREND -> ChartType.LINE;
            case CONTRIBUTION -> ChartType.DONUT;
            case TOP_N -> ChartType.HORIZONTAL_BAR;
            case CORRELATION -> ChartType.SCATTER;
            case DISTRIBUTION -> ChartType.HISTOGRAM;
            case KPI -> ChartType.KPI;
            case DETAIL -> ChartType.TABLE;
            default -> ChartType.BAR;
        };
    }
}