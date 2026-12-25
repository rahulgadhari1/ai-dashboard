package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.util.*;

/** Result-equivalence evaluation; callers supply independently verified expected rows. */
@Service
public class SqlAccuracyEvaluationService {
    public record CaseResult(String id, boolean correct, String diagnostic) {}
    public record Report(int total, int correct, double accuracyPercent, boolean passes95,
                         List<CaseResult> cases) {}
    public Report evaluate(Map<String, List<Map<String, Object>>> expected,
                           Map<String, List<Map<String, Object>>> actual) {
        if (expected.isEmpty()) throw new IllegalArgumentException("Nonempty ground-truth benchmark required");
        List<CaseResult> results = new ArrayList<>();
        int correct = 0;
        for (var entry : expected.entrySet()) {
            boolean ok = actual.containsKey(entry.getKey()) && canonicalRows(entry.getValue()).equals(canonicalRows(actual.get(entry.getKey())));
            if (ok) correct++;
            results.add(new CaseResult(entry.getKey(), ok, ok ? "MATCH" : "RESULT_MISMATCH_OR_MISSING"));
        }
        double percent = 100.0 * correct / expected.size();
        return new Report(expected.size(), correct, percent, percent > 95.0, List.copyOf(results));
    }
    private List<String> canonicalRows(List<Map<String, Object>> rows) {
        if (rows == null) return List.of();
        List<String> out = new ArrayList<>();
        for (var row : rows) {
            TreeMap<String, String> sorted = new TreeMap<>();
            row.forEach((k,v) -> sorted.put(k.toLowerCase(Locale.ROOT), value(v)));
            out.add(sorted.toString());
        }
        Collections.sort(out);
        return out;
    }
    private String value(Object v) {
        if (v == null) return "NULL";
        if (v instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
        return v.toString();
    }
}
