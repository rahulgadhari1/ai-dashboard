package com.bayer.ai.aidashboard.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DashboardSummary {

    private Integer rowCount;

    private String businessIntent;

    private String datasetType;

    private List<ColumnMetadata> columns;

    private List<String> recommendedVisuals;
}