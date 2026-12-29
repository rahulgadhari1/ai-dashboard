package com.bayer.ai.aidashboard.strategy;

import com.bayer.ai.aidashboard.service.MeasureRoleResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.util.*;

@Component
public class ComparisonInsightStrategy implements InsightStrategy {

    private final MeasureRoleResolver measureRoleResolver;

    public ComparisonInsightStrategy(
            MeasureRoleResolver measureRoleResolver) {

        this.measureRoleResolver = measureRoleResolver;
    }

    @Override
    public List<String> generate(
            List<Map<String, Object>> data) {

        if (data == null || data.isEmpty()) {
            return List.of();
        }

        String category =
                measureRoleResolver.resolveDimensionColumn(
                        null,
                        data
                );

        String metric =
                measureRoleResolver.resolvePrimaryMeasure(data);

        if (category == null || metric == null) {
            return List.of();
        }

        Map<String, List<BigDecimal>> grouped =
                new LinkedHashMap<>();

        for (Map<String, Object> row : data) {

            if (row == null) {
                continue;
            }

            BigDecimal value =
                    MeasureRoleResolver.toBigDecimal(
                            row.get(metric)
                    );

            if (value == null) {
                continue;
            }

            String key = Objects.toString(
                    row.get(category),
                    "Unspecified"
            );

            grouped.computeIfAbsent(
                    key,
                    ignored -> new ArrayList<>()
            ).add(value);
        }

        if (grouped.isEmpty()) {
            return List.of();
        }

        boolean additive =
                measureRoleResolver.isAdditive(metric);

        Map<String, BigDecimal> aggregated =
                new LinkedHashMap<>();

        grouped.forEach((key, values) -> {

            BigDecimal sum = values.stream()
                    .reduce(
                            BigDecimal.ZERO,
                            BigDecimal::add
                    );

            BigDecimal result = additive
                    ? sum
                    : sum.divide(
                    BigDecimal.valueOf(values.size()),
                    6,
                    RoundingMode.HALF_UP
            );

            aggregated.put(key, result);
        });

        List<Map.Entry<String, BigDecimal>> sorted =
                aggregated.entrySet().stream()
                        .sorted(
                                Map.Entry
                                        .<String, BigDecimal>comparingByValue()
                                        .reversed()
                        )
                        .toList();

        DecimalFormat df =
                new DecimalFormat("#,##0.##");

        String metricLabel =
                prettyName(metric).toLowerCase(Locale.ENGLISH);

        Map.Entry<String, BigDecimal> leader =
                sorted.get(0);

        List<String> insights = new ArrayList<>();

        insights.add(
                leader.getKey()
                        + " leads in "
                        + metricLabel
                        + " with "
                        + df.format(leader.getValue())
                        + "."
        );

        if (sorted.size() >= 2) {

            Map.Entry<String, BigDecimal> runnerUp =
                    sorted.get(1);

            BigDecimal gap = leader.getValue()
                    .subtract(runnerUp.getValue());

            insights.add(
                    leader.getKey()
                            + " exceeds "
                            + runnerUp.getKey()
                            + " by "
                            + df.format(gap)
                            + "."
            );

            if (runnerUp.getValue().compareTo(BigDecimal.ZERO) > 0) {

                BigDecimal gapPct = gap
                        .multiply(BigDecimal.valueOf(100))
                        .divide(
                                runnerUp.getValue(),
                                2,
                                RoundingMode.HALF_UP
                        );

                insights.add(
                        "The leader is "
                                + df.format(gapPct)
                                + "% above the runner-up."
                );
            }
        }

        if (sorted.size() >= 3) {

            Map.Entry<String, BigDecimal> lowest =
                    sorted.get(sorted.size() - 1);

            insights.add(
                    "The lowest "
                            + metricLabel
                            + " was recorded for "
                            + lowest.getKey()
                            + " at "
                            + df.format(lowest.getValue())
                            + "."
            );
        }

        return insights;
    }

    private String prettyName(String column) {

        if (column == null || column.isBlank()) {
            return "Metric";
        }

        String spaced = column.replace('_', ' ').trim();

        return Character.toUpperCase(spaced.charAt(0))
                + spaced.substring(1);
    }
}