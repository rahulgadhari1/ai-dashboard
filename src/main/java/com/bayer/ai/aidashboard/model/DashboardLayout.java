package com.bayer.ai.aidashboard.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class DashboardLayout {

    private String title;

    private List<WidgetDefinition> widgets =
            new ArrayList<>();
}