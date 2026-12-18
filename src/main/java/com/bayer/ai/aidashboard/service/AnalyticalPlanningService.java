package com.bayer.ai.aidashboard.service;

import org.springframework.stereotype.Service;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class AnalyticalPlanningService {
    public AnalyticalPlan plan(String question) { return plan(null, question); }
    /** Intent parsing is schema-independent. Connection-scoped resolution follows separately. */
    public AnalyticalPlan plan(String connectionId, String question) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        boolean quart = q.contains("quartile"), half = q.contains("bottom half") || q.contains("top half");
        boolean rank = Pattern.compile("\\b(rank|ranking|ranked|quartile|percentile|highest|lowest|top\\s+\\d+|bottom\\s+\\d+)\\b").matcher(q).find();
        boolean partition = q.contains("within each") || q.contains("within every") || q.contains("across each") || q.contains("for each");
        boolean flag = q.contains("flag"), all = q.contains("all ") || q.contains("every ");
        List<AnalyticalPlan.BucketRequirement> buckets = new ArrayList<>();
        if (quart) buckets.add(new AnalyticalPlan.BucketRequirement(4, q.contains("bottom quartile") ? 4 : 1, "DESC"));
        if (half) buckets.add(new AnalyticalPlan.BucketRequirement(2, q.contains("bottom half") ? 2 : 1, "DESC"));
        return new AnalyticalPlan(question, rank, quart, half, partition, flag, all, buckets,
                List.of("Use only requested measures; aggregate independent facts separately", "Resolve dimensions and measures against selected connection metadata"));
    }
}
