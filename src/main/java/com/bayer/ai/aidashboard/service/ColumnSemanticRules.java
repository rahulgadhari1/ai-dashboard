package com.bayer.ai.aidashboard.service;
import com.bayer.ai.aidashboard.model.ColumnMetadata;
import java.util.*;
final class ColumnSemanticRules {
    private ColumnSemanticRules() {}
    static boolean isIdentifier(ColumnMetadata c) {
        if (c == null) return false;
        String n = c.getName() == null ? "" : c.getName().toLowerCase(Locale.ROOT);
        return "IDENTIFIER".equalsIgnoreCase(c.getRole()) || n.equals("id") || n.endsWith("_id") || n.endsWith("_key") || n.endsWith("_uuid");
    }
    static boolean isNonAdditive(String n) {
        if (n == null) return false;
        n = n.toLowerCase(Locale.ROOT);
        return n.matches(".*(rank|quartile|percentile|_half|_bucket|_pct|percentage|ratio|rate|average|_avg|flag|indicator).*");
    }
    static boolean isMeasure(ColumnMetadata c) {
        return c != null && "MEASURE".equalsIgnoreCase(c.getRole()) && "NUMBER".equalsIgnoreCase(c.getType()) && !isIdentifier(c) && !isNonAdditive(c.getName());
    }
    static boolean isTimeDimension(ColumnMetadata c) {
        return c != null && ("TIME".equalsIgnoreCase(c.getRole()) || ("DIMENSION".equalsIgnoreCase(c.getRole()) && "DATE".equalsIgnoreCase(c.getType())));
    }
}