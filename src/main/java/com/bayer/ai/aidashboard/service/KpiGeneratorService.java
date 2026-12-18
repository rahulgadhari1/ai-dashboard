package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.DashboardDecision;
import org.springframework.stereotype.Service;

import java.util.DoubleSummaryStatistics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class KpiGeneratorService {

    public Map<String,Object> generate(
            DashboardDecision decision,
            List<Map<String,Object>> data) {

        Map<String,Object> kpis =
                new LinkedHashMap<>();

        if (data == null
                || data.isEmpty()) {

            return kpis;
        }

        String metricColumn =
                findMetricColumn(
                        data.get(0));

        if (metricColumn == null) {

            return kpis;
        }

        DoubleSummaryStatistics stats =
                data.stream()
                        .mapToDouble(
                                row ->
                                        ((Number)
                                                row.get(metricColumn))
                                                .doubleValue())
                        .summaryStatistics();

        kpis.put(
                "total",
                stats.getSum());

        kpis.put(
                "average",
                stats.getAverage());

        kpis.put(
                "maximum",
                stats.getMax());

        kpis.put(
                "minimum",
                stats.getMin());

        kpis.put(
                "records",
                data.size());

        return kpis;
    }

    private String findMetricColumn(
            Map<String,Object> row) {

        return row.entrySet()
                .stream()
                .filter(
                        e ->
                                e.getValue()
                                        instanceof Number)
                .map(
                        Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }
}
