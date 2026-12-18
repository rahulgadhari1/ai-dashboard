package com.bayer.ai.aidashboard.strategy;

import org.springframework.stereotype.Component;

import java.text.DecimalFormat;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
public class TrendInsightStrategy
        implements InsightStrategy {

    @Override
    public List<String> generate(
            List<Map<String,Object>> data) {

        if (data == null
                || data.isEmpty()) {

            return List.of(
                    "No trend insights available.");
        }

        String valueColumn =
                findNumericColumn(
                        data.get(0));

        String dateColumn =
                findDateColumn(
                        data.get(0));

        if (valueColumn == null
                || dateColumn == null) {

            return List.of(
                    "Insufficient data for trend analysis.");
        }

        Map<String,Object> maxRow =
                data.stream()
                        .max(
                                Comparator.comparingDouble(
                                        r -> ((Number)
                                                r.get(valueColumn))
                                                .doubleValue()))
                        .orElse(
                                data.get(0));

        Map<String,Object> minRow =
                data.stream()
                        .min(
                                Comparator.comparingDouble(
                                        r -> ((Number)
                                                r.get(valueColumn))
                                                .doubleValue()))
                        .orElse(
                                data.get(0));

        double max =
                ((Number)
                        maxRow.get(valueColumn))
                        .doubleValue();

        double min =
                ((Number)
                        minRow.get(valueColumn))
                        .doubleValue();

        double avg =
                data.stream()
                        .mapToDouble(
                                r -> ((Number)
                                        r.get(valueColumn))
                                        .doubleValue())
                        .average()
                        .orElse(0);

        double growth =
                min == 0
                        ? 0
                        : ((max - min) / min) * 100;

        DecimalFormat df =
                new DecimalFormat("#,##0.00");

        return List.of(

                "Highest sales were recorded in "
                        + formatPeriod(
                        maxRow.get(dateColumn))
                        + " ("
                        + df.format(max)
                        + ")",

                "Lowest sales were recorded in "
                        + formatPeriod(
                        minRow.get(dateColumn))
                        + " ("
                        + df.format(min)
                        + ")",

                "Average monthly sales were "
                        + df.format(avg),

                "Variation between peak and lowest month was "
                        + df.format(growth)
                        + "%"
        );
    }

    private String findNumericColumn(
            Map<String,Object> row) {

        return row.entrySet()
                .stream()
                .filter(
                        e -> e.getValue()
                                instanceof Number)
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }

    private String findDateColumn(
            Map<String,Object> row) {

        return row.keySet()
                .stream()
                .filter(k ->
                        k.toLowerCase()
                                .contains("month")
                                || k.toLowerCase()
                                .contains("date")
                                || k.toLowerCase()
                                .contains("period"))
                .findFirst()
                .orElse(null);
    }

    private String formatPeriod(
            Object value) {

        try {

            java.time.LocalDate date;

            if (value instanceof java.sql.Timestamp ts) {

                date =
                        ts.toLocalDateTime()
                                .toLocalDate();
            }
            else {

                date =
                        java.time.LocalDate.parse(
                                value.toString()
                                        .substring(
                                                0,
                                                10));
            }

            return date.getMonth()
                    .name()
                    .substring(0, 1)
                    +
                    date.getMonth()
                            .name()
                            .substring(1)
                            .toLowerCase()
                    +
                    " "
                    +
                    date.getYear();

        } catch (Exception ex) {

            return String.valueOf(value);
        }
    }
}