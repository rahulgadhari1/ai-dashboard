package com.bayer.ai.aidashboard.strategy;

import com.bayer.ai.aidashboard.service.MeasureRoleResolver;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.text.DecimalFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;

@Component
public class TrendInsightStrategy implements InsightStrategy {

    private static final DateTimeFormatter MONTH_YEAR =
            DateTimeFormatter.ofPattern(
                    "MMMM yyyy",
                    Locale.ENGLISH
            );

    private final MeasureRoleResolver measureRoleResolver;

    public TrendInsightStrategy(
            MeasureRoleResolver measureRoleResolver) {

        this.measureRoleResolver = measureRoleResolver;
    }

    @Override
    public List<String> generate(
            List<Map<String, Object>> data) {

        if (data == null || data.isEmpty()) {
            return List.of("No trend insights available.");
        }

        String metric =
                measureRoleResolver.resolvePrimaryMeasure(data);

        String dateColumn =
                measureRoleResolver.resolveDateColumn(data);

        if (metric == null || dateColumn == null) {
            return List.of(
                    "Insufficient data for trend analysis."
            );
        }

        boolean additive =
                measureRoleResolver.isAdditive(metric);

        Map<LocalDate, List<BigDecimal>> grouped =
                new TreeMap<>();

        int excluded = 0;

        for (Map<String, Object> row : data) {

            if (row == null) {
                excluded++;
                continue;
            }

            BigDecimal value =
                    MeasureRoleResolver.toBigDecimal(
                            row.get(metric)
                    );

            LocalDate date =
                    parseDate(row.get(dateColumn));

            if (value == null || date == null) {
                excluded++;
                continue;
            }

            grouped.computeIfAbsent(
                    date,
                    ignored -> new ArrayList<>()
            ).add(value);
        }

        if (grouped.isEmpty()) {
            return List.of(
                    "No valid chronological data available."
            );
        }

        Map<LocalDate, BigDecimal> series =
                new TreeMap<>();

        grouped.forEach((date, values) -> {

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

            series.put(date, result);
        });

        List<Map.Entry<LocalDate, BigDecimal>> entries =
                new ArrayList<>(series.entrySet());

        DecimalFormat df =
                new DecimalFormat("#,##0.##");

        String metricLabel =
                prettyName(metric).toLowerCase(Locale.ENGLISH);

        List<String> insights = new ArrayList<>();

        Map.Entry<LocalDate, BigDecimal> first =
                entries.get(0);

        Map.Entry<LocalDate, BigDecimal> last =
                entries.get(entries.size() - 1);

        if (entries.size() == 1) {

            insights.add(
                    prettyName(metric)
                            + " for "
                            + formatDate(first.getKey())
                            + " was "
                            + df.format(first.getValue())
                            + "."
            );

            return insights;
        }

        Map.Entry<LocalDate, BigDecimal> highest =
                entries.stream()
                        .max(Map.Entry.comparingByValue())
                        .orElseThrow();

        Map.Entry<LocalDate, BigDecimal> lowest =
                entries.stream()
                        .min(Map.Entry.comparingByValue())
                        .orElseThrow();

        insights.add(
                "Highest "
                        + metricLabel
                        + " occurred in "
                        + formatDate(highest.getKey())
                        + " at "
                        + df.format(highest.getValue())
                        + "."
        );

        insights.add(
                "Lowest "
                        + metricLabel
                        + " occurred in "
                        + formatDate(lowest.getKey())
                        + " at "
                        + df.format(lowest.getValue())
                        + "."
        );

        BigDecimal absoluteChange =
                last.getValue().subtract(first.getValue());

        String direction = absoluteChange.signum() > 0
                ? "increased"
                : absoluteChange.signum() < 0
                ? "decreased"
                : "remained unchanged";

        insights.add(
                "From "
                        + formatDate(first.getKey())
                        + " to "
                        + formatDate(last.getKey())
                        + ", "
                        + metricLabel
                        + " "
                        + direction
                        + " by "
                        + df.format(absoluteChange.abs())
                        + "."
        );

        if (first.getValue().compareTo(BigDecimal.ZERO) > 0) {

            BigDecimal percentageChange =
                    absoluteChange
                            .multiply(BigDecimal.valueOf(100))
                            .divide(
                                    first.getValue(),
                                    2,
                                    RoundingMode.HALF_UP
                            );

            insights.add(
                    "Overall percentage change was "
                            + df.format(percentageChange)
                            + "%."
            );
        }

        int increases = 0;
        int decreases = 0;
        int unchanged = 0;

        for (int i = 1; i < entries.size(); i++) {

            BigDecimal previous =
                    entries.get(i - 1).getValue();

            BigDecimal current =
                    entries.get(i).getValue();

            int comparison =
                    current.compareTo(previous);

            if (comparison > 0) {
                increases++;
            } else if (comparison < 0) {
                decreases++;
            } else {
                unchanged++;
            }
        }

        insights.add(
                "Across "
                        + (entries.size() - 1)
                        + " consecutive observations, "
                        + metricLabel
                        + " increased "
                        + increases
                        + " times, decreased "
                        + decreases
                        + " times, and remained unchanged "
                        + unchanged
                        + " times."
        );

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

        insights.add(
                "Average "
                        + metricLabel
                        + " across "
                        + entries.size()
                        + " periods was "
                        + df.format(average)
                        + (additive
                        ? ", with a combined total of "
                        + df.format(total)
                        : "")
                        + "."
        );

        if (excluded > 0) {

            insights.add(
                    excluded
                            + " rows were excluded from trend calculations "
                            + "because the date or metric was invalid."
            );
        }

        return insights;
    }

    private LocalDate parseDate(Object value) {

        if (value == null) {
            return null;
        }

        if (value instanceof LocalDate date) {
            return date;
        }

        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime().toLocalDate();
        }

        if (value instanceof LocalDateTime dateTime) {
            return dateTime.toLocalDate();
        }

        if (value instanceof OffsetDateTime dateTime) {
            return dateTime.toLocalDate();
        }

        if (value instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate();
        }

        String text = value.toString().trim();

        try {

            if (text.matches("\\d{4}-\\d{2}")) {

                return LocalDate.parse(
                        text + "-01"
                );
            }

            if (text.length() >= 10) {

                return LocalDate.parse(
                        text.substring(0, 10)
                );
            }

            if (text.matches("\\d{4}")) {

                return LocalDate.of(
                        Integer.parseInt(text),
                        1,
                        1
                );
            }

        } catch (DateTimeParseException
                 | NumberFormatException ignored) {

            return null;
        }

        return null;
    }

    private String formatDate(LocalDate date) {

        return MONTH_YEAR.format(date);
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