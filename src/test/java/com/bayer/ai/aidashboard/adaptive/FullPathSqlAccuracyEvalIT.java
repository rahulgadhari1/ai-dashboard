package com.bayer.ai.aidashboard.adaptive;

import com.bayer.ai.aidashboard.model.DashboardResponse;
import com.bayer.ai.aidashboard.service.AgentService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@SpringBootTest
@ActiveProfiles("eval")
@EnabledIfSystemProperty(named = "eval.live", matches = "true")
public class FullPathSqlAccuracyEvalIT {

    @Autowired
    private AgentService agentService;

    @Autowired
    private DatabaseConnectionRegistry connections;

    @Autowired
    private ObjectMapper mapper;

    public record EvalCase(
            String id,
            String connectionId,
            String category,
            String difficulty,
            String expectedMode,
            String question,
            String goldenSql,
            boolean orderSensitive
    ) {}

    public record EvalResult(
            String id,
            String category,
            String difficulty,
            String expectedMode,
            String observedMode,
            boolean modeMatched,
            boolean sanityPassed,
            boolean generatedOk,
            boolean executedOk,
            boolean resultMatched,
            long latencyMs,
            String sql,
            String error
    ) {}

    public record EvalReport(
            String timestampUtc,
            int totalCases,
            double modeMatchPct,
            double sanityPassPct,
            double sqlGeneratePassPct,
            double sqlExecutePassPct,
            double sqlExactMatchPct,
            Map<String, String> byDifficulty,
            Map<String, String> byCategory,
            List<EvalResult> results
    ) {}

    private record ComparisonOutcome(
            boolean matched,
            String diffSummary
    ) {}

    @Test
    void runFullUserPathEvaluation() throws Exception {

        List<EvalCase> cases;

        try (InputStream is = new ClassPathResource(
                "eval/golden_sql_eval.json"
        ).getInputStream()) {

            cases = mapper.readValue(
                    is,
                    new TypeReference<List<EvalCase>>() {}
            );
        }

        cases = filterCasesBySystemProperty(cases);

        List<EvalResult> results = new ArrayList<>();

        int modeMatchCount = 0;
        int sanityPassCount = 0;

        int sqlTotal = 0;
        int sqlGenPass = 0;
        int sqlExecPass = 0;
        int sqlMatchPass = 0;

        for (EvalCase tc : cases) {

            long start = System.currentTimeMillis();

            String expectedMode = tc.expectedMode() == null
                    ? "SQL"
                    : tc.expectedMode()
                    .trim()
                    .toUpperCase(Locale.ROOT);

            String observedMode = "ERROR";

            boolean modeMatched = false;
            boolean sanityPassed = false;
            boolean genOk = false;
            boolean execOk = false;
            boolean matchOk = false;

            String sql = null;
            String err = null;

            try {

                DashboardResponse resp =
                        agentService.analyze(tc.question());

                observedMode = EvalRuntimeGuard.normalizeModeForReport(
                        classifyObservedMode(resp)
                );

                modeMatched = expectedMode.equals(observedMode);

                if (modeMatched) {
                    modeMatchCount++;
                }

                sanityPassed = passesSanityChecks(tc, resp);

                if (sanityPassed) {
                    sanityPassCount++;
                }

                if ("SQL".equals(expectedMode)) {

                    sqlTotal++;

                    sql = resp == null ? null : resp.getSql();

                    if (sql != null
                            && !sql.isBlank()
                            && !sql.startsWith("LOCAL_FILE")) {

                        genOk = true;
                        sqlGenPass++;

                        DataSource ds =
                                connections.get(tc.connectionId());

                        JdbcTemplate jdbc = new JdbcTemplate(ds);

                        List<Map<String, Object>> actualRows =
                                jdbc.queryForList(sql);

                        execOk = true;
                        sqlExecPass++;

                        if (tc.goldenSql() != null
                                && !tc.goldenSql().isBlank()) {

                            List<Map<String, Object>> expectedRows =
                                    jdbc.queryForList(tc.goldenSql());

                            ComparisonOutcome cmp = compareRows(
                                    expectedRows,
                                    actualRows,
                                    tc.orderSensitive()
                            );

                            matchOk = cmp.matched();

                            if (matchOk) {
                                sqlMatchPass++;
                            } else {
                                err = cmp.diffSummary();
                            }

                        } else {
                            err = "Golden SQL is missing";
                        }

                    } else {

                        String insightMsg =
                                resp == null
                                        || resp.getInsights() == null
                                        || resp.getInsights().isEmpty()
                                        ? "No SQL returned"
                                        : String.join(
                                        " | ",
                                        resp.getInsights()
                                );

                        err = "Expected SQL but got mode="
                                + observedMode
                                + ": "
                                + insightMsg;

                        if (EvalRuntimeGuard
                                .isNonRecoverablePlanFailure(err)) {

                            err = "[NON_RECOVERABLE] " + err;
                        }
                    }

                } else {

                    matchOk = modeMatched && sanityPassed;

                    if (!matchOk) {
                        err = "Mode/sanity mismatch (expected="
                                + expectedMode
                                + ", observed="
                                + observedMode
                                + ")";
                    }
                }

            } catch (Exception ex) {

                err = ex.getClass().getSimpleName()
                        + ": "
                        + ex.getMessage();

                if (EvalRuntimeGuard
                        .isNonRecoverablePlanFailure(err)) {

                    err = "[NON_RECOVERABLE] " + err;
                }

                observedMode =
                        EvalRuntimeGuard.normalizeModeForReport("ERROR");
            }

            long elapsed =
                    System.currentTimeMillis() - start;

            results.add(
                    new EvalResult(
                            tc.id(),
                            tc.category(),
                            tc.difficulty(),
                            expectedMode,
                            observedMode,
                            modeMatched,
                            sanityPassed,
                            genOk,
                            execOk,
                            matchOk,
                            elapsed,
                            sql,
                            err
                    )
            );
        }

        EvalReport report = new EvalReport(
                Instant.now().toString(),
                cases.size(),
                pct(modeMatchCount, cases.size()),
                pct(sanityPassCount, cases.size()),
                pct(sqlGenPass, sqlTotal),
                pct(sqlExecPass, sqlTotal),
                pct(sqlMatchPass, sqlTotal),
                summarizeBy(results, EvalResult::difficulty),
                summarizeBy(results, EvalResult::category),
                results
        );

        printReport(
                report,
                modeMatchCount,
                sanityPassCount,
                sqlGenPass,
                sqlExecPass,
                sqlMatchPass,
                sqlTotal
        );

        writeReportJson(report);
    }

    private List<EvalCase> filterCasesBySystemProperty(
            List<EvalCase> cases
    ) {

        String rawIds = System.getProperty("eval.caseIds");

        if (rawIds == null || rawIds.isBlank()) {
            return cases;
        }

        Set<String> allowed = Arrays.stream(rawIds.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());

        if (allowed.isEmpty()) {
            return cases;
        }

        return cases.stream()
                .filter(c -> allowed.contains(c.id()))
                .toList();
    }

    private String classifyObservedMode(
            DashboardResponse resp
    ) {

        if (resp == null) {
            return "ERROR";
        }

        String sql = resp.getSql();

        String chartType = Objects.toString(
                resp.getChartType(),
                ""
        ).toUpperCase(Locale.ROOT);

        if (sql != null
                && sql.startsWith("LOCAL_FILE_SEARCH")) {

            return "FILE_SEARCH";
        }

        if (sql != null
                && sql.startsWith("LOCAL_FILE :")) {

            return "FILE_ANALYSIS";
        }

        if ("CLARIFICATION".equals(chartType)) {
            return "ABSTAIN";
        }

        if ("ERROR".equals(chartType)) {
            return "ERROR";
        }

        if (sql != null && !sql.isBlank()) {
            return "SQL";
        }

        return chartType.isBlank()
                ? "UNKNOWN"
                : chartType;
    }

    private boolean passesSanityChecks(
            EvalCase tc,
            DashboardResponse resp
    ) {

        if (resp == null) {
            return false;
        }

        List<?> records = resp.getRecords();

        if (records != null) {

            for (Object item : records) {

                if (!(item instanceof Map<?, ?> row)) {
                    continue;
                }

                for (Object val : row.values()) {

                    if (val instanceof Double d
                            && (d.isNaN() || d.isInfinite())) {

                        return false;
                    }

                    if (val instanceof Float f
                            && (f.isNaN() || f.isInfinite())) {

                        return false;
                    }
                }
            }
        }

        String expectedMode = tc.expectedMode() == null
                ? "SQL"
                : tc.expectedMode()
                .trim()
                .toUpperCase(Locale.ROOT);

        if ("ABSTAIN".equals(expectedMode)) {

            return resp.getInsights() != null
                    && !resp.getInsights().isEmpty();
        }

        if ("FILE_SEARCH".equals(expectedMode)) {

            return resp.getFiles() != null;
        }

        if ("FILE_ANALYSIS".equals(expectedMode)) {

            return resp.getSql() != null
                    && resp.getSql().startsWith("LOCAL_FILE :");
        }

        if (resp.getInsights() == null
                || resp.getInsights().isEmpty()) {

            return false;
        }

        if (records != null
                && records.size() > 1
                && (
                "CONTRIBUTION".equalsIgnoreCase(tc.category())
                        || "DRILL_DOWN".equalsIgnoreCase(tc.category())
        )) {

            Map<String, List<BigDecimal>> shareColumns =
                    new LinkedHashMap<>();

            for (Object item : records) {

                if (!(item instanceof Map<?, ?> row)) {
                    continue;
                }

                for (Map.Entry<?, ?> entry : row.entrySet()) {

                    String key = String.valueOf(
                            entry.getKey()
                    ).toLowerCase(Locale.ROOT);

                    boolean shareColumn =
                            key.contains("pct")
                                    || key.contains("share")
                                    || key.contains("contribution");

                    if (!shareColumn) {
                        continue;
                    }

                    if (entry.getValue() instanceof Number n) {

                        try {

                            BigDecimal value =
                                    new BigDecimal(n.toString());

                            shareColumns
                                    .computeIfAbsent(
                                            key,
                                            ignored -> new ArrayList<>()
                                    )
                                    .add(value);

                        } catch (NumberFormatException ex) {

                            return false;
                        }
                    }
                }
            }

            for (List<BigDecimal> values : shareColumns.values()) {

                if (values.size() != records.size()) {
                    continue;
                }

                boolean allHundred = values.stream()
                        .allMatch(
                                value -> value.compareTo(
                                        BigDecimal.valueOf(100)
                                ) == 0
                        );

                if (allHundred) {
                    return false;
                }
            }
        }

        return true;
    }

    private ComparisonOutcome compareRows(
            List<Map<String, Object>> expected,
            List<Map<String, Object>> actual,
            boolean orderSensitive
    ) {

        if (expected.size() != actual.size()) {

            return new ComparisonOutcome(
                    false,
                    "Row count mismatch (expected="
                            + expected.size()
                            + ", actual="
                            + actual.size()
                            + ")"
            );
        }

        if (expected.isEmpty()) {
            return new ComparisonOutcome(true, null);
        }

        List<String> expNorm = expected.stream()
                .map(this::canonicalRow)
                .collect(Collectors.toCollection(ArrayList::new));

        List<String> actNorm = actual.stream()
                .map(this::canonicalRow)
                .collect(Collectors.toCollection(ArrayList::new));

        if (!orderSensitive) {

            Collections.sort(expNorm);
            Collections.sort(actNorm);
        }

        if (expNorm.equals(actNorm)) {
            return new ComparisonOutcome(true, null);
        }

        for (int i = 0; i < expNorm.size(); i++) {

            if (!expNorm.get(i).equals(actNorm.get(i))) {

                return new ComparisonOutcome(
                        false,
                        "Diff row "
                                + i
                                + " | exp=["
                                + expNorm.get(i)
                                + "] vs act=["
                                + actNorm.get(i)
                                + "]"
                );
            }
        }

        return new ComparisonOutcome(
                false,
                "Value mismatch"
        );
    }

    private String canonicalRow(
            Map<String, Object> row
    ) {

        return row.entrySet()
                .stream()
                .map(
                        entry -> String.valueOf(entry.getKey())
                                .trim()
                                .toLowerCase(Locale.ROOT)
                                + "="
                                + normalizeCell(entry.getValue())
                )
                .sorted()
                .collect(Collectors.joining("|"));
    }

    private String normalizeCell(Object val) {

        if (val == null) {
            return "NULL";
        }

        if (val instanceof Number n) {

            try {

                return new BigDecimal(n.toString())
                        .setScale(2, RoundingMode.HALF_UP)
                        .stripTrailingZeros()
                        .toPlainString();

            } catch (NumberFormatException ex) {

                return String.valueOf(val);
            }
        }

        if (val instanceof Timestamp ts) {
            return ts.toLocalDateTime()
                    .toLocalDate()
                    .toString();
        }

        if (val instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }

        if (val instanceof LocalDateTime ldt) {
            return ldt.toLocalDate().toString();
        }

        if (val instanceof LocalDate ld) {
            return ld.toString();
        }

        if (val instanceof Date d) {
            return d.toInstant()
                    .atZone(ZoneOffset.UTC)
                    .toLocalDate()
                    .toString();
        }

        return String.valueOf(val)
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    private Map<String, String> summarizeBy(
            List<EvalResult> results,
            Function<EvalResult, String> keyFn
    ) {

        Map<String, List<EvalResult>> grouped =
                results.stream()
                        .collect(
                                Collectors.groupingBy(
                                        r -> Objects.toString(
                                                keyFn.apply(r),
                                                "UNKNOWN"
                                        ),
                                        LinkedHashMap::new,
                                        Collectors.toList()
                                )
                        );

        Map<String, String> out = new LinkedHashMap<>();

        grouped.forEach((key, items) -> {

            long passed = items.stream()
                    .filter(
                            r -> r.modeMatched()
                                    && (
                                    "SQL".equals(r.expectedMode())
                                            ? r.resultMatched()
                                            : r.sanityPassed()
                            )
                    )
                    .count();

            out.put(
                    key,
                    passed
                            + "/"
                            + items.size()
                            + " ("
                            + String.format(
                            Locale.ROOT,
                            "%.1f%%",
                            pct((int) passed, items.size())
                    )
                            + ")"
            );
        });

        return out;
    }

    private void printReport(
            EvalReport report,
            int modeOk,
            int sanityOk,
            int genOk,
            int execOk,
            int matchOk,
            int sqlTotal
    ) {

        System.out.println(
                "\n================ FULL-PATH EVAL REPORT ================"
        );

        System.out.printf(
                "Total Cases : %d%n",
                report.totalCases()
        );

        System.out.printf(
                "Mode Match %% : %.1f%% (%d/%d)%n",
                report.modeMatchPct(),
                modeOk,
                report.totalCases()
        );

        System.out.printf(
                "Sanity Pass %% : %.1f%% (%d/%d)%n",
                report.sanityPassPct(),
                sanityOk,
                report.totalCases()
        );

        System.out.printf(
                "SQL Gen/Exec/Match: %.1f%% / %.1f%% / %.1f%% (of %d SQL cases)%n",
                report.sqlGeneratePassPct(),
                report.sqlExecutePassPct(),
                report.sqlExactMatchPct(),
                sqlTotal
        );

        System.out.println(
                "---------------- BY DIFFICULTY -------------------------"
        );

        report.byDifficulty().forEach(
                (key, value) ->
                        System.out.printf(
                                "%-14s : %s%n",
                                key,
                                value
                        )
        );

        System.out.println(
                "---------------- BY CATEGORY ---------------------------"
        );

        report.byCategory().forEach(
                (key, value) ->
                        System.out.printf(
                                "%-16s : %s%n",
                                key,
                                value
                        )
        );

        System.out.println(
                "---------------- CASE DETAILS --------------------------"
        );

        for (EvalResult result : report.results()) {

            boolean passed = result.modeMatched()
                    && (
                    "SQL".equals(result.expectedMode())
                            ? result.resultMatched()
                            : result.sanityPassed()
            );

            System.out.printf(
                    "[%s] %-32s %-8s exp=%-13s obs=%-13s %6dms %s%n",
                    passed ? "PASS" : "FAIL",
                    result.id(),
                    result.difficulty(),
                    result.expectedMode(),
                    result.observedMode(),
                    result.latencyMs(),
                    result.error() == null
                            ? ""
                            : "| " + result.error()
            );
        }

        System.out.println(
                "========================================================\n"
        );
    }

    private void writeReportJson(
            EvalReport report
    ) {

        try {

            Path out = Path.of(
                    "target",
                    "full-path-eval-report.json"
            );

            Files.createDirectories(out.getParent());

            mapper.copy()
                    .enable(SerializationFeature.INDENT_OUTPUT)
                    .writeValue(
                            out.toFile(),
                            report
                    );

            System.out.println(
                    "Saved report to: "
                            + out.toAbsolutePath()
            );

        } catch (IOException ex) {

            System.err.println(
                    "Could not write report: "
                            + ex.getMessage()
            );
        }
    }

    private double pct(
            int numerator,
            int denominator
    ) {

        return denominator == 0
                ? 0.0
                : (100.0 * numerator) / denominator;
    }
}