package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.DashboardDecision;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class InsightGeneratorService {

    private final InsightStrategyFactory
            strategyFactory;

    public List<String> generateInsights(
            DashboardDecision decision,
            List<Map<String,Object>> data) {

        return strategyFactory
                .get(decision.getIntent())
                .generate(data);
    }
}