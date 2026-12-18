package com.bayer.ai.aidashboard.model;

import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class Widget {

    private String type;

    private String title;

    private String chartType;

    private List<String> labels;

    private List<Double> values;

    private List<ChartSeries> series;

    private List<Map<String, Object>> tableData;

    private String value;

    private String insight;

    private List<String> columns;

    // NEW
    private List<FileWidgetItem> files;
}