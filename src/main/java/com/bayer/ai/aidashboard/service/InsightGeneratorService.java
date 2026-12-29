package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.DashboardDecision;
import com.bayer.ai.aidashboard.strategy.InsightStrategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class InsightGeneratorService {

    private static final DateTimeFormatter MONTH_LABEL_FORMAT =
            DateTimeFormatter.ofPattern(
                    "MMMM yyyy",
                    Locale.ENGLISH
            );

    private final InsightStrategyFactory strategyFactory;
    private final MeasureRoleResolver measureRoleResolver;

    public List<String> generateInsights(
            DashboardDecision decision,
            List<Map<String, Object>> data) {

        if (data == null || data.isEmpty()) {
            return List.of(
                    "No records available to generate insights."
            );
        }

        if (decision != null && decision.getIntent() != null) {

            try {

                InsightStrategy strategy =
                        strategyFactory.get(decision.getIntent());

                if (strategy != null) {

                    List<String> delegated =
                            strategy.generate(data);

                    if (delegated != null
                            && !delegated.isEmpty()
                            && !isGenericPlaceholder(delegated)) {

                        return delegated;
                    }
                }

            } catch (Exception ex) {

                log.debug(
                        "Strategy insight generation skipped for intent={}",
                        decision.getIntent(),
                        ex
                );
            }
        }

        String dimensionColumn =
                measureRoleResolver.resolveDimensionColumn(
                        decision,
                        data
                );

        String measureColumn =
                measureRoleResolver.resolvePrimaryMeasure(
                        decision,
                        data
                );

        if (measureColumn == null) {

            return List.of(
                    "Returned " + data.size()
                            + " rows without a usable numeric measure."
            );
        }

        boolean additive =
                measureRoleResolver.isAdditive(measureColumn);

        Map<String, List<BigDecimal>> grouped =
                groupValues(
                        data,
                        dimensionColumn,
                        measureColumn
                );

        if (grouped.isEmpty()) {

            return List.of(
                    "No valid numeric values found for "
                            + prettyName(measureColumn)
                            + "."
            );
        }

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

        List<Map.Entry<String, BigDecimal>> entries =
                new ArrayList<>(aggregated.entrySet());

        Map.Entry<String, BigDecimal> peak =
                entries.stream()
                        .max(Map.Entry.comparingByValue())
                        .orElseThrow();

        Map.Entry<String, BigDecimal> trough =
                entries.stream()
                        .min(Map.Entry.comparingByValue())
                        .orElseThrow();

        BigDecimal total = entries.stream()
                .map(Map.Entry::getValue)
                .reduce(
                        BigDecimal.ZERO,
                        BigDecimal::add
                );

        BigDecimal average = total.divide(
                BigDecimal.valueOf(entries.size()),
                4,
                RoundingMode.HALF_UP
        );

        String measureLabel =
                prettyName(measureColumn);

        List<String> insights = new ArrayList<>();

        if (entries.size() == 1) {

            insights.add(
                    measureLabel
                            + " for "
                            + formatPeriodOrLabel(peak.getKey())
                            + " was "
                            + formatNumber(peak.getValue())
                            + "."
            );

        } else {

            insights.add(
                    "Highest "
                            + measureLabel.toLowerCase(Locale.ENGLISH)
                            + " occurred in "
                            + formatPeriodOrLabel(peak.getKey())
                            + " at "
                            + formatNumber(peak.getValue())
                            + "."
            );

            insights.add(
                    "Lowest "
                            + measureLabel.toLowerCase(Locale.ENGLISH)
                            + " occurred in "
                            + formatPeriodOrLabel(trough.getKey())
                            + " at "
                            + formatNumber(trough.getValue())
                            + "."
            );

            String summary =
                    "Average "
                            + measureLabel.toLowerCase(Locale.ENGLISH)
                            + " across "
                            + entries.size()
                            + " groups was "
                            + formatNumber(average);

            if (additive) {

                summary +=
                        ", with a combined total of "
                                + formatNumber(total);
            }

            insights.add(summary + ".");

            if (trough.getValue().compareTo(BigDecimal.ZERO) > 0) {

                BigDecimal spread = peak.getValue()
                        .subtract(trough.getValue())
                        .multiply(BigDecimal.valueOf(100))
                        .divide(
                                trough.getValue(),
                                2,
                                RoundingMode.HALF_UP
                        );

                insights.add(
                        "The difference between the highest and lowest "
                                + "groups was "
                                + formatNumber(spread)
                                + "% relative to the lowest group."
                );
            }
        }

        appendSecondaryInsight(
                insights,
                data,
                measureColumn
        );

        appendDataQualityInsight(
                insights,
                data,
                measureColumn
        );

        return insights;
    }

    private Map<String, List<BigDecimal>> groupValues(
            List<Map<String, Object>> data,
            String dimensionColumn,
            String measureColumn) {

        Map<String, List<BigDecimal>> grouped =
                new LinkedHashMap<>();

        for (Map<String, Object> row : data) {

            if (row == null) {
                continue;
            }

            BigDecimal value =
                    MeasureRoleResolver.toBigDecimal(
                            row.get(measureColumn)
                    );

            if (value == null) {
                continue;
            }

            String key = dimensionColumn == null
                    ? "All records"
                    : Objects.toString(
                    row.get(dimensionColumn),
                    "Unspecified"
            );

            grouped.computeIfAbsent(
                    key,
                    ignored -> new ArrayList<>()
            ).add(value);
        }

        return grouped;
    }

    private void appendSecondaryInsight(
            List<String> insights,
            List<Map<String, Object>> data,
            String primaryColumn) {

        List<String> secondaryColumns =
                measureRoleResolver.findSecondaryMeasures(
                        data,
                        primaryColumn
                );

        if (secondaryColumns.isEmpty()) {
            return;
        }

        String secondaryColumn = secondaryColumns.get(0);

        List<BigDecimal> values = data.stream()
                .filter(Objects::nonNull)
                .map(row ->
                        MeasureRoleResolver.toBigDecimal(
                                row.get(secondaryColumn)
                        )
                )
                .filter(Objects::nonNull)
                .toList();

        if (values.isEmpty()) {
            return;
        }

        BigDecimal sum = values.stream()
                .reduce(
                        BigDecimal.ZERO,
                        BigDecimal::add
                );

        boolean additive =
                measureRoleResolver.isAdditive(secondaryColumn);

        BigDecimal result = additive
                ? sum
                : sum.divide(
                BigDecimal.valueOf(values.size()),
                4,
                RoundingMode.HALF_UP
        );

        insights.add(
                "Companion metric "
                        + prettyName(secondaryColumn)
                        + (additive ? " totaled " : " averaged ")
                        + formatNumber(result)
                        + "."
        );
    }

    private void appendDataQualityInsight(
            List<String> insights,
            List<Map<String, Object>> data,
            String measureColumn) {

        long valid = data.stream()
                .filter(Objects::nonNull)
                .filter(row ->
                        MeasureRoleResolver.toBigDecimal(
                                row.get(measureColumn)
                        ) != null
                )
                .count();

        long missing = data.size() - valid;

        if (missing > 0) {

            insights.add(
                    missing
                            + " of "
                            + data.size()
                            + " rows were excluded because "
                            + prettyName(measureColumn)
                            + " was missing or non-numeric."
            );
        }
    }

    private boolean isGenericPlaceholder(
            List<String> candidates) {

        return candidates.stream()
                .allMatch(value ->
                        value == null
                                || value.isBlank()
                                || value.toLowerCase(Locale.ROOT)
                                .contains("placeholder")
                );
    }

    private String formatPeriodOrLabel(String raw) {

        if (raw == null || raw.isBlank()) {
            return "N/A";
        }

        String text = raw.trim();

        try {

            if (text.matches("\\d{4}-\\d{2}-\\d{2}")) {

                LocalDate date = LocalDate.parse(text);

                return date.getDayOfMonth() == 1
                        ? MONTH_LABEL_FORMAT.format(date)
                        : date.toString();
            }

            if (text.matches("\\d{4}-\\d{2}-\\d{2}T.*")) {

                LocalDate date;

                try {
                    date = OffsetDateTime.parse(text).toLocalDate();
                } catch (DateTimeParseException ex) {
                    date = LocalDate.parse(text.substring(0, 10));
                }

                return date.getDayOfMonth() == 1
                        ? MONTH_LABEL_FORMAT.format(date)
                        : date.toString();
            }

        } catch (DateTimeParseException ignored) {
            return text;
        }

        return text;
    }

    private String formatNumber(BigDecimal value) {

        return new DecimalFormat("#,##0.##")
                .format(value);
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