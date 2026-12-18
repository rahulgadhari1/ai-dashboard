package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.VisualizationDecision;
import org.springframework.stereotype.Service;

import java.text.DecimalFormat;
import java.util.*;

@Service
public class InsightService {

    private static final DecimalFormat FORMAT =
            new DecimalFormat("#,##0.00");

    public String generateInsight(
            VisualizationDecision decision,
            List<Map<String,Object>> data) {

        if (data == null || data.isEmpty()) {
            return "No records found.";
        }

        if (decision.isTimeSeries()) {

            return generateTimeSeriesInsight(
                    decision,
                    data);
        }

        if (decision.isGroupedCategoryChart()) {

            return generateGroupedCategoryInsight(
                    decision,
                    data);
        }

        if ("doughnut".equalsIgnoreCase(
                decision.getChartType())) {

            return generateContributionInsight(
                    decision,
                    data);
        }

        if ("horizontalBar".equalsIgnoreCase(
                decision.getChartType())) {

            return generateRankingInsight(
                    decision,
                    data);
        }

        return generateCategoryInsight(
                decision,
                data);
    }

    private void appendExecutiveSummary(
            StringBuilder insight,
            List<Map<String,Object>> data,
            String metricColumn,
            String dimensionColumn,
            List<Double> values) {

        double max =
                Collections.max(values);

        double min =
                Collections.min(values);

        int maxIndex =
                values.indexOf(max);

        int minIndex =
                values.indexOf(min);

        String topLabel =
                getLabel(
                        data,
                        maxIndex,
                        dimensionColumn);

        String lowLabel =
                getLabel(
                        data,
                        minIndex,
                        dimensionColumn);

        insight.append(
                String.format(
                        "%s recorded the highest %s of %s. ",
                        topLabel,
                        pretty(metricColumn),
                        FORMAT.format(max)));

        insight.append(
                String.format(
                        "%s recorded the lowest %s of %s. ",
                        lowLabel,
                        pretty(metricColumn),
                        FORMAT.format(min)));
    }

    private void appendGrowthInsight(
            StringBuilder insight,
            List<Double> values) {

        if (values.size() < 2) {
            return;
        }

        double first = values.get(0);
        double last = values.get(values.size() - 1);

        if (first == 0) {
            return;
        }

        double growth =
                ((last - first) / first) * 100;

        if (Math.abs(growth) < 5) {

            insight.append(
                    "Performance remained relatively stable over the analyzed period. ");

        } else if (growth > 0) {

            insight.append(
                    String.format(
                            "Overall growth of %.1f%% was observed across the selected period. ",
                            growth));

        } else {

            insight.append(
                    String.format(
                            "Overall decline of %.1f%% was observed across the selected period. ",
                            Math.abs(growth)));
        }
    }

    private void appendVolatilityInsight(
            StringBuilder insight,
            List<Double> values) {

        double avg =
                values.stream()
                        .mapToDouble(Double::doubleValue)
                        .average()
                        .orElse(0);

        if (avg == 0) {
            return;
        }

        double variance = 0;

        for (double value : values) {

            variance +=
                    Math.pow(
                            value - avg,
                            2);
        }

        variance =
                variance / values.size();

        double stdDev =
                Math.sqrt(variance);

        double cv =
                (stdDev / avg) * 100;

        if (cv > 30) {

            insight.append(
                    "Significant variability is present in the data, indicating inconsistent performance across observations. ");

        } else if (cv < 10) {

            insight.append(
                    "Performance is highly consistent with limited variation across observations. ");
        }
    }

    private void appendConcentrationInsight(
            StringBuilder insight,
            List<Double> values) {

        List<Double> sorted =
                new ArrayList<>(values);

        sorted.sort(
                Collections.reverseOrder());

        double total =
                sorted.stream()
                        .mapToDouble(Double::doubleValue)
                        .sum();

        if (total == 0) {
            return;
        }

        int topCount =
                Math.min(
                        3,
                        sorted.size());

        double topSum = 0;

        for (int i = 0;
             i < topCount;
             i++) {

            topSum += sorted.get(i);
        }

        double contribution =
                (topSum / total) * 100;

        insight.append(
                String.format(
                        "The top %d contributors account for %.1f%% of the total value. ",
                        topCount,
                        contribution));
    }

    private void appendOutlierInsight(
            StringBuilder insight,
            List<Map<String,Object>> data,
            String dimensionColumn,
            List<Double> values) {

        double avg =
                values.stream()
                        .mapToDouble(Double::doubleValue)
                        .average()
                        .orElse(0);

        double variance = 0;

        for (double value : values) {

            variance +=
                    Math.pow(
                            value - avg,
                            2);
        }

        variance =
                variance / values.size();

        double stdDev =
                Math.sqrt(variance);

        if (stdDev == 0) {
            return;
        }

        for (int i = 0;
             i < values.size();
             i++) {

            double zScore =
                    (values.get(i) - avg)
                            / stdDev;

            if (Math.abs(zScore) > 2) {

                String label =
                        getLabel(
                                data,
                                i,
                                dimensionColumn);

                insight.append(
                        String.format(
                                "%s appears to be an outlier compared with the remaining observations. ",
                                label));

                return;
            }
        }
    }

    private List<Double> extractValues(
            List<Map<String,Object>> data,
            String metricColumn) {

        List<Double> values =
                new ArrayList<>();

        for (Map<String,Object> row : data) {

            Object value =
                    row.get(metricColumn);

            if (value instanceof Number n) {

                values.add(
                        n.doubleValue());
            }
        }

        return values;
    }

    private String findPrimaryMetric(
            Map<String,Object> row) {

        for (Map.Entry<String,Object> entry :
                row.entrySet()) {

            if (entry.getValue()
                    instanceof Number) {

                return entry.getKey();
            }
        }

        return null;
    }

    private String findPrimaryDimension(
            Map<String,Object> row,
            String metricColumn) {

        for (String column :
                row.keySet()) {

            if (!column.equals(metricColumn)) {
                return column;
            }
        }

        return null;
    }

    private String getLabel(
            List<Map<String,Object>> data,
            int index,
            String dimensionColumn) {

        if (dimensionColumn == null) {
            return "Record";
        }

        Object value =
                data.get(index)
                        .get(dimensionColumn);

        return value == null
                ? "Unknown"
                : value.toString();
    }

    private String pretty(
            String value) {

        return value.replace("_", " ");
    }

    private String generateTimeSeriesInsight(
            VisualizationDecision decision,
            List<Map<String,Object>> data) {

        String metric = null;

        if (decision.getMetricColumns() != null
                && !decision.getMetricColumns().isEmpty()) {

            metric =
                    decision.getMetricColumns()
                            .get(0);
        }

        if (metric == null) {

            metric =
                    findNumericColumn(
                            data.get(0));
        }

        if (metric == null) {

            return "No numeric measures found for trend analysis.";
        }

        List<Double> values =
                extractValues(data, metric);

        double max =
                Collections.max(values);

        double min =
                Collections.min(values);

        int maxIndex =
                values.indexOf(max);

        int minIndex =
                values.indexOf(min);

        String maxPeriod =
                data.get(maxIndex)
                        .get(decision.getLabelColumn())
                        .toString();

        String minPeriod =
                data.get(minIndex)
                        .get(decision.getLabelColumn())
                        .toString();

        double first =
                values.get(0);

        double last =
                values.get(values.size() - 1);

        double growth =
                first == 0
                        ? 0
                        : ((last - first) / first) * 100;

        return String.format(
                "%s recorded the highest value of %,.2f. "
                        + "%s recorded the lowest value of %,.2f. "
                        + "%s %.1f%% was observed across the analyzed period.",
                maxPeriod,
                max,
                minPeriod,
                min,
                growth >= 0
                        ? "Overall growth of"
                        : "Overall decline of",
                Math.abs(growth));
    }

    private String generateGroupedCategoryInsight(
            VisualizationDecision decision,
            List<Map<String,Object>> data) {

        String regionColumn =
                decision.getDimensionColumns().get(0);

        String metric = null;

        if (decision.getMetricColumns() != null
                && !decision.getMetricColumns().isEmpty()) {

            metric =
                    decision.getMetricColumns()
                            .get(0);
        }

        if (metric == null) {

            metric =
                    findNumericColumn(
                            data.get(0));
        }

        if (metric == null) {

            return "No measurable values available.";
        }

        Map<String, Double> totals =
                new HashMap<>();

        for (Map<String,Object> row : data) {

            String category =
                    String.valueOf(
                            row.get(regionColumn));

            double value =
                    ((Number) row.get(metric))
                            .doubleValue();

            totals.merge(
                    category,
                    value,
                    Double::sum);
        }

        String topCategory = null;
        String bottomCategory = null;

        double max = Double.MIN_VALUE;
        double min = Double.MAX_VALUE;

        for (Map.Entry<String,Double> entry :
                totals.entrySet()) {

            if (entry.getValue() > max) {

                max = entry.getValue();
                topCategory = entry.getKey();
            }

            if (entry.getValue() < min) {

                min = entry.getValue();
                bottomCategory = entry.getKey();
            }
        }

        return String.format(
                "%s generated the highest total sales of %,.2f. "
                        + "%s generated the lowest total sales of %,.2f. "
                        + "The performance gap between the strongest and weakest category is %.1f%%.",
                topCategory,
                max,
                bottomCategory,
                min,
                ((max - min) / min) * 100);
    }

    private String generateContributionInsight(
            VisualizationDecision decision,
            List<Map<String,Object>> data) {

        String metric = null;

        if (decision.getMetricColumns() != null
                && !decision.getMetricColumns().isEmpty()) {

            metric =
                    decision.getMetricColumns()
                            .get(0);
        }

        if (metric == null) {

            metric =
                    findNumericColumn(
                            data.get(0));
        }

        if (metric == null) {

            return "Contribution analysis cannot be generated because no numeric values were found.";
        }

        double total =
                extractValues(data, metric)
                        .stream()
                        .mapToDouble(Double::doubleValue)
                        .sum();

        double max =
                extractValues(data, metric)
                        .stream()
                        .mapToDouble(Double::doubleValue)
                        .max()
                        .orElse(0);

        double contribution =
                (max / total) * 100;

        return String.format(
                "The largest contributor accounts for %.1f%% of the total value.",
                contribution);
    }

    private String generateRankingInsight(
            VisualizationDecision decision,
            List<Map<String,Object>> data) {

        if (data == null || data.isEmpty()) {
            return "No ranking data available.";
        }

        String dimension =
                decision.getLabelColumn();

        String metric =
                findNumericColumn(
                        data.get(0));

        if (metric == null) {
            return "Ranking analysis completed.";
        }

        Map<String,Object> first =
                data.get(0);

        Object metricValue =
                first.get(metric);

        if (!(metricValue instanceof Number number)) {
            return "Ranking analysis completed.";
        }

        return String.format(
                "%s ranked first with %,.2f.",
                first.get(dimension),
                number.doubleValue());
    }

    private String generateCategoryInsight(
            VisualizationDecision decision,
            List<Map<String, Object>> data) {

        if (data == null || data.isEmpty()) {
            return "No data available for analysis.";
        }

        String resolvedDimension =
                decision.getLabelColumn();

        if (resolvedDimension == null
                || resolvedDimension.isBlank()) {

            resolvedDimension =
                    findDimensionColumn(
                            data.get(0));
        }

        final String dimension =
                resolvedDimension;

        String metric = null;

        if (decision.getMetricColumns() != null
                && !decision.getMetricColumns().isEmpty()) {

            metric =
                    decision.getMetricColumns()
                            .get(0);
        }

        if (metric == null) {

            metric =
                    findNumericColumn(
                            data.get(0));
        }

        /*
         * PURE CATEGORICAL QUERY
         *
         * Example:
         * SELECT DISTINCT brand_name
         * FROM products
         */

        if (metric == null) {

            List<String> categories =
                    data.stream()
                            .map(row ->
                                    String.valueOf(
                                            row.get(dimension)))
                            .filter(Objects::nonNull)
                            .distinct()
                            .toList();

            if (categories.isEmpty()) {
                return "No categorical values found.";
            }

            String examples =
                    categories.stream()
                            .limit(5)
                            .reduce(
                                    (a, b) -> a + ", " + b)
                            .orElse("");

            return String.format(
                    "Found %d distinct %s values. Examples include %s.",
                    categories.size(),
                    pretty(dimension),
                    examples
            );
        }

        List<Double> values =
                extractValues(
                        data,
                        metric);

        if (values.isEmpty()) {

            return String.format(
                    "No measurable %s values were available for analysis.",
                    pretty(metric)
            );
        }

        double total =
                values.stream()
                        .mapToDouble(Double::doubleValue)
                        .sum();

        double max =
                Collections.max(values);

        double min =
                Collections.min(values);

        int maxIndex =
                values.indexOf(max);

        int minIndex =
                values.indexOf(min);

        String maxLabel =
                getLabel(
                        data,
                        maxIndex,
                        dimension);

        String minLabel =
                getLabel(
                        data,
                        minIndex,
                        dimension);

        double average =
                total / values.size();

        double contribution =
                total == 0
                        ? 0
                        : (max / total) * 100;

        double spread =
                average == 0
                        ? 0
                        : ((max - min) / average) * 100;

        StringBuilder insight =
                new StringBuilder();

        insight.append(
                String.format(
                        "%s recorded the highest %s of %s. ",
                        maxLabel,
                        pretty(metric),
                        FORMAT.format(max)));

        insight.append(
                String.format(
                        "%s recorded the lowest %s of %s. ",
                        minLabel,
                        pretty(metric),
                        FORMAT.format(min)));

        insight.append(
                String.format(
                        "%s contributes %.1f%% of total %s. ",
                        maxLabel,
                        contribution,
                        pretty(metric)));

        if (max > average * 1.5) {

            insight.append(
                    String.format(
                            "%s significantly outperforms the average category performance. ",
                            maxLabel));
        }

        insight.append(
                String.format(
                        "Performance spread across categories is %.1f%%.",
                        spread));

        return insight.toString();
    }

    private String findDimensionColumn(
            Map<String, Object> row) {

        if (row == null || row.isEmpty()) {
            return null;
        }

        return row.entrySet()
                .stream()
                .filter(e ->
                        !(e.getValue()
                                instanceof Number))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(
                        row.keySet()
                                .iterator()
                                .next());
    }

    private String findNumericColumn(
            Map<String, Object> row) {

        if (row == null || row.isEmpty()) {
            return null;
        }

        return row.entrySet()
                .stream()
                .filter(entry ->
                        entry.getValue() instanceof Number)
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }
}