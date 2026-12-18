package com.bayer.ai.aidashboard.strategy;

import org.springframework.stereotype.Component;

import java.text.DecimalFormat;
import java.util.List;
import java.util.Map;

@Component
public class ContributionInsightStrategy
        implements InsightStrategy {

    @Override
    public List<String> generate(
            List<Map<String,Object>> data) {

        String metric =
                findMetric(data);

        if (metric == null) {

            return List.of();
        }

        double total =
                data.stream()
                        .mapToDouble(
                                r -> ((Number)
                                        r.get(metric))
                                        .doubleValue())
                        .sum();

        double largest =
                data.stream()
                        .mapToDouble(
                                r -> ((Number)
                                        r.get(metric))
                                        .doubleValue())
                        .max()
                        .orElse(0);

        double pct =
                total == 0
                        ? 0
                        : largest * 100 / total;

        return List.of(
                "Largest contributor accounts for "
                        + new DecimalFormat("#0.0")
                        .format(pct)
                        + "% of total value."
        );
    }

    private String findMetric(
            List<Map<String,Object>> data) {

        return data.get(0)
                .entrySet()
                .stream()
                .filter(
                        e -> e.getValue()
                                instanceof Number)
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }
}