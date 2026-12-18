package com.bayer.ai.aidashboard.model;

import lombok.Data;

import java.util.List;

@Data
public class ChartSeries {

    private String name;

    private List<Double> values;
}
