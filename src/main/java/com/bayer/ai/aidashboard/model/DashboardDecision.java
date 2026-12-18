package com.bayer.ai.aidashboard.model;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class DashboardDecision {

    private AnalyticsIntent intent;

    private ChartType chartType;

    private String xAxis;

    private String yAxis;

    private String insightType;
}