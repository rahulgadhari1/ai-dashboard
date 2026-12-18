package com.bayer.ai.aidashboard.service;

import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class ChartTypeService {

    public String determineChartType(
            Map<String, Object> row) {

        String firstColumn =
                row.keySet()
                        .iterator()
                        .next()
                        .toLowerCase();

        if (firstColumn.contains("month")
                || firstColumn.contains("date")
                || firstColumn.contains("year")) {

            return "line";
        }

        return "bar";
    }
}