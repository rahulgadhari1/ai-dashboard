package com.bayer.ai.aidashboard.service;
import java.util.*;
public record AnalyticalPlan(String originalQuestion, boolean ranking, boolean quartiles, boolean halves,
                             boolean partitioned, boolean flagAll, boolean allEntities, List < BucketRequirement > buckets,
                             List < String > invariants, List < RankingRequirement > rankings, boolean needsClarification, String clarificationQuestion) {
    public AnalyticalPlan {
        originalQuestion = Objects.requireNonNullElse(originalQuestion, "");
        buckets = List.copyOf(buckets);
        invariants = List.copyOf(invariants);
        rankings = List.copyOf(rankings);
    }
    public AnalyticalPlan(String q, boolean r, boolean qu, boolean h, boolean p, boolean f, boolean a, List < BucketRequirement > b, List < String > i) {
        this(q, r, qu, h, p, f, a, b, i, List.of(), false, null);
    }
    public record BucketRequirement(int count, int targetBucket, String direction) {
        public BucketRequirement {
            if (count < 2 || targetBucket < 1 || targetBucket > count) throw new IllegalArgumentException("Invalid bucket");
        }
    }
    public record RankingRequirement(String measure, String direction, String partitionDimension, String method) {}
    public boolean plainRanking() {
        return ranking && !quartiles && !halves && !originalQuestion.toLowerCase(Locale.ROOT).contains("percentile");
    }
    public String requirementsText() {
        StringBuilder b = new StringBuilder("QUESTION: ").append(originalQuestion).append('\n');
        for (String s: invariants) b.append("- ").append(s).append('\n');
        for (RankingRequirement r: rankings) b.append("- Authorized ranking: ").append(r).append('\n');
        for (BucketRequirement r: buckets) b.append("- Bucket: ").append(r).append('\n');
        return b.toString();
    }
}
