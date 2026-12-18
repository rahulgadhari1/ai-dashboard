package com.bayer.ai.aidashboard.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Builder
@Data
@NoArgsConstructor
@AllArgsConstructor
public class VisualizationDecision {

    private String widgetType;

    private String chartType;

    private String labelColumn;

    private List<String> metricColumns;

    private boolean multiSeries;

    private boolean timeSeries;

    private String seriesColumn;

    private List<String> dimensionColumns;

    private boolean groupedCategoryChart;

    private boolean stackedChart;
}