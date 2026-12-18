package com.bayer.ai.aidashboard.strategy;

import java.util.List;
import java.util.Map;

public interface InsightStrategy {

    List<String> generate(
            List<Map<String,Object>> data);
}