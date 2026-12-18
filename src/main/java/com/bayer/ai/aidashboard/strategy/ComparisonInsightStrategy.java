package com.bayer.ai.aidashboard.strategy;

import org.springframework.stereotype.Component;

import java.text.DecimalFormat;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
public class ComparisonInsightStrategy
        implements InsightStrategy {

    @Override
    public List<String> generate(
            List<Map<String,Object>> data) {

        if (data.isEmpty()) {

            return List.of();
        }

        String category =
                data.get(0)
                        .keySet()
                        .stream()
                        .filter(k ->
                                !(data.get(0).get(k)
                                        instanceof Number))
                        .findFirst()
                        .orElse(null);

        String metric =
                data.get(0)
                        .entrySet()
                        .stream()
                        .filter(
                                e ->
                                        e.getValue()
                                                instanceof Number)
                        .map(Map.Entry::getKey)
                        .findFirst()
                        .orElse(null);

        if (category == null
                || metric == null) {

            return List.of();
        }

        Map<String,Object> highest =
                data.stream()
                        .max(
                                Comparator.comparingDouble(
                                        r -> ((Number)
                                                r.get(metric))
                                                .doubleValue()))
                        .orElse(data.get(0));

        DecimalFormat df =
                new DecimalFormat("#,##0.00");

        return List.of(

                highest.get(category)
                        + " leads with "
                        + df.format(
                        ((Number)
                                highest.get(metric))
                                .doubleValue())
        );
    }
}