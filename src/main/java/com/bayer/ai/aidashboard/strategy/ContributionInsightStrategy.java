package com.bayer.ai.aidashboard.strategy;

import com.bayer.ai.aidashboard.service.MeasureRoleResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@Component
public class ContributionInsightStrategy implements InsightStrategy {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal SHARE_SUM_TOLERANCE = BigDecimal.valueOf(2);

    private final MeasureRoleResolver measureRoleResolver;

    public ContributionInsightStrategy(MeasureRoleResolver measureRoleResolver) {
        this.measureRoleResolver = measureRoleResolver;
    }

    @Override
    public List<String> generate(List<Map<String, Object>> data) {

        if (data == null || data.isEmpty()) {
            return List.of();
        }

        String metric = measureRoleResolver.resolvePrimaryMeasure(data);
        String category = measureRoleResolver.resolveDimensionColumn(null, data);

        if (metric == null || category == null) {
            return List.of();
        }

        Map<String, BigDecimal> grouped = new LinkedHashMap<>();

        for (Map<String, Object> row : data) {

            if (row == null) {
                continue;
            }

            BigDecimal value = MeasureRoleResolver.toBigDecimal(row.get(metric));

            if (value == null) {
                continue;
            }

            String key = Objects.toString(row.get(category), "Unspecified");

            grouped.merge(key, value, BigDecimal::add);
        }

        if (grouped.isEmpty()) {
            return List.of();
        }

        BigDecimal total = grouped.values().stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        boolean hasNegative = grouped.values().stream()
                .anyMatch(value -> value.compareTo(BigDecimal.ZERO) < 0);

        boolean additive = measureRoleResolver.isAdditive(metric);

        boolean precomputedShare = !additive
                && isPrecomputedShareSeries(grouped, total, hasNegative);

        if (!additive && !precomputedShare) {
            return List.of(
                    "Contribution percentages are not calculated for "
                            + prettyName(metric)
                            + " because it is classified as non-additive."
            );
        }

        if (total.compareTo(BigDecimal.ZERO) <= 0 || hasNegative) {
            return List.of(
                    "Contribution shares cannot be reliably calculated "
                            + "because the total is non-positive or "
                            + "some categories contain negative values."
            );
        }

        List<Map.Entry<String, BigDecimal>> sorted = grouped.entrySet().stream()
                .sorted(
                        Map.Entry.<String, BigDecimal>comparingByValue().reversed()
                )
                .toList();

        DecimalFormat numberFormat = new DecimalFormat("#,##0.##");
        DecimalFormat percentFormat = new DecimalFormat("#,##0.##");

        Map.Entry<String, BigDecimal> top = sorted.get(0);

        List<String> insights = new ArrayList<>();

        if (precomputedShare) {

            BigDecimal topShare = top.getValue();

            if (sorted.size() == 1
                    && topShare.compareTo(HUNDRED) == 0) {

                insights.add(
                        top.getKey()
                                + " represents 100.0% of the currently filtered subset for "
                                + prettyName(metric).toLowerCase(Locale.ENGLISH)
                                + "."
                );

                return insights;
            }

            if (sorted.size() == 1
                    && topShare.compareTo(BigDecimal.ZERO) > 0
                    && topShare.compareTo(HUNDRED) < 0) {

                BigDecimal companionTotal = findCompanionTotal(data, metric);

                if (companionTotal != null
                        && companionTotal.compareTo(BigDecimal.ZERO) > 0) {

                    BigDecimal impliedOverall = companionTotal.multiply(HUNDRED)
                            .divide(topShare, 2, RoundingMode.HALF_UP);

                    insights.add(
                            top.getKey()
                                    + " accounts for "
                                    + percentFormat.format(topShare)
                                    + "% of the overall total ("
                                    + numberFormat.format(companionTotal)
                                    + " of ~"
                                    + numberFormat.format(impliedOverall)
                                    + ")."
                    );

                    return insights;
                }
            }

            insights.add(
                    top.getKey()
                            + " accounts for "
                            + percentFormat.format(topShare)
                            + "% of total "
                            + prettyName(metric).toLowerCase(Locale.ENGLISH)
                            + "."
            );

            if (sorted.size() >= 2) {

                Map.Entry<String, BigDecimal> second = sorted.get(1);

                BigDecimal topTwoShare = topShare.add(second.getValue());

                insights.add(
                        "The top two contributors, "
                                + top.getKey()
                                + " and "
                                + second.getKey()
                                + ", account for "
                                + percentFormat.format(topTwoShare)
                                + "% of the total."
                );
            }

            if (sorted.size() >= 3) {

                int topCount = Math.min(3, sorted.size());

                BigDecimal topThreeShare = sorted.stream()
                        .limit(topCount)
                        .map(Map.Entry::getValue)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);

                insights.add(
                        "The top "
                                + topCount
                                + " categories contribute "
                                + percentFormat.format(topThreeShare)
                                + "% of the overall total."
                );
            }

            return insights;
        }

        BigDecimal topShare = percentage(top.getValue(), total);

        insights.add(
                top.getKey()
                        + " contributes "
                        + percentFormat.format(topShare)
                        + "% of total "
                        + prettyName(metric).toLowerCase(Locale.ENGLISH)
                        + " ("
                        + numberFormat.format(top.getValue())
                        + " of "
                        + numberFormat.format(total)
                        + ")."
        );

        if (sorted.size() >= 2) {

            Map.Entry<String, BigDecimal> second = sorted.get(1);

            BigDecimal topTwoTotal = top.getValue().add(second.getValue());

            BigDecimal topTwoShare = percentage(topTwoTotal, total);

            insights.add(
                    "The top two contributors, "
                            + top.getKey()
                            + " and "
                            + second.getKey()
                            + ", account for "
                            + percentFormat.format(topTwoShare)
                            + "% of the total."
            );
        }

        if (sorted.size() >= 3) {

            int topCount = Math.min(3, sorted.size());

            BigDecimal topThreeTotal = sorted.stream()
                    .limit(topCount)
                    .map(Map.Entry::getValue)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal topThreeShare = percentage(topThreeTotal, total);

            insights.add(
                    "The top "
                            + topCount
                            + " categories contribute "
                            + percentFormat.format(topThreeShare)
                            + "% of the overall total."
            );
        }

        return insights;
    }

    private BigDecimal findCompanionTotal(
            List<Map<String, Object>> data,
            String shareMetric) {

        List<String> secondaries =
                measureRoleResolver.findSecondaryMeasures(data, shareMetric);

        for (String col : secondaries) {

            if (!measureRoleResolver.isAdditive(col)) {
                continue;
            }

            BigDecimal sum = BigDecimal.ZERO;

            for (Map<String, Object> row : data) {

                if (row == null) {
                    continue;
                }

                BigDecimal val =
                        MeasureRoleResolver.toBigDecimal(row.get(col));

                if (val != null) {
                    sum = sum.add(val);
                }
            }

            if (sum.compareTo(BigDecimal.ZERO) > 0) {
                return sum;
            }
        }

        return null;
    }

    private boolean isPrecomputedShareSeries(
            Map<String, BigDecimal> grouped,
            BigDecimal total,
            boolean hasNegative) {

        if (hasNegative || grouped.isEmpty()) {
            return false;
        }

        boolean allInPercentRange = grouped.values().stream()
                .allMatch(value ->
                        value.compareTo(BigDecimal.ZERO) >= 0
                                && value.compareTo(HUNDRED) <= 0
                );

        if (!allInPercentRange) {
            return false;
        }

        if (grouped.size() == 1) {
            return true;
        }

        BigDecimal diff = total.subtract(HUNDRED).abs();

        return diff.compareTo(SHARE_SUM_TOLERANCE) <= 0;
    }

    private BigDecimal percentage(BigDecimal part, BigDecimal total) {

        if (total.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }

        return part.multiply(HUNDRED)
                .divide(total, 4, RoundingMode.HALF_UP);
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