package com.bayer.ai.aidashboard.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class WidgetDefinition {

    // ==========================================
    // Widget Identification
    // ==========================================

    private String widgetId;

    private String title;

    private String type;

    private String dataSource;

    // ==========================================
    // KPI Configuration
    // ==========================================

    private String metric;

    @JsonProperty("valueField")
    @JsonAlias({"value_field", "valuefield"})
    private String valueField;

    private String aggregation;

    // ==========================================
    // Widget Dimensions
    // ==========================================

    private Integer width;

    private Integer height;

    // ==========================================
    // Chart Axis Configuration
    // ==========================================

    @JsonProperty("xAxis")
    @JsonAlias({"xaxis", "x_axis"})
    private String xAxis;

    @JsonProperty("yAxis")
    @JsonAlias({"yaxis", "y_axis"})
    @JsonFormat(
            with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY
    )
    private List<String> yAxis;

    // ==========================================
    // Multi-Series Configuration
    // ==========================================

    @JsonProperty("seriesField")
    @JsonAlias({"series_field", "seriesfield"})
    private String seriesField;

    // ==========================================
    // Additional Chart Configuration
    // ==========================================

    private Boolean drillDown;

    private String chartCategory;

    // ==========================================
    // Table Configuration
    // ==========================================

    private List<String> columns;
}