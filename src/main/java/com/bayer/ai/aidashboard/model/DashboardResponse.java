package com.bayer.ai.aidashboard.model;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Builder
@Data
public class DashboardResponse {

    private String prompt;

    private String sql;

    private String chartType;

    private Object intent;

    private Integer recordCount;

    // keep for debugging only
    private List<Map<String,Object>> records;

    private List<String> insights;

    private Map<String,Object> kpis;

    private Widget widget;

    private List<Widget> widgets;

    private List<FileWidgetItem> files = new ArrayList<>();

    // NEW
    private DashboardLayout layout;

    // NEW
    private Map<String,Object> datasets;
}