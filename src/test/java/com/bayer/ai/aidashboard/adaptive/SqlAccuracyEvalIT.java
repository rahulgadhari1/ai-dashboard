package com.bayer.ai.aidashboard.adaptive;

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
import java.util.stream.Collectors;

@SpringBootTest
@ActiveProfiles("eval")
@EnabledIfSystemProperty(named = "eval.live", matches = "true")
public class SqlAccuracyEvalIT {

    @Autowired
    private AdaptiveSqlOrchestrator orchestrator;

    @Autowired
    private DatabaseConnectionRegistry connections;

    @Autowired
    private ObjectMapper mapper;

    public record EvalCase(
            String id,
            String connectionId,
            String category,
            String question,
            String goldenSql,
            boolean orderSensitive
    ) {}

    public record EvalResult(
            String id,
            String category,
            String question,
            boolean generatedOk,
            boolean executedOk,
            boolean resultMatched,
            long latencyMs,
            String generatedSql,
            String error
    ) {}

    public record EvalReport(
            String timestampUtc,
            int totalCases,
            double generatePassPct,
            double executePassPct,
            double exactMatchPct,
            Map<String, String> byCategory,
            List<EvalResult> results
    ) {}

    private record ComparisonOutcome(
            boolean matched,
            String diffSummary
    ) {}

    @Test
    void runGoldenSqlEvaluation() throws Exception {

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

        int genPass = 0;
        int execPass = 0;
        int matchPass = 0;

        for (EvalCase tc : cases) {

            long start = System.currentTimeMillis();

            boolean genOk = false;
            boolean execOk = false;
            boolean matchOk = false;

            String generatedSql = null;
            String err = null;

            try {

                generatedSql = orchestrator.generate(
                        tc.connectionId(),
                        tc.question()
                );

                if (generatedSql == null
                        || generatedSql.isBlank()) {

                    throw new IllegalStateException(
                            "SQL generation returned empty SQL"
                    );
                }

                genOk = true;
                genPass++;

                DataSource ds =
                        connections.get(tc.connectionId());

                JdbcTemplate jdbc = new JdbcTemplate(ds);

                List<Map<String, Object>> actualRows =
                        jdbc.queryForList(generatedSql);

                execOk = true;
                execPass++;

                if (tc.goldenSql() == null
                        || tc.goldenSql().isBlank()) {

                    throw new IllegalStateException(
                            "Golden SQL is missing for case: "
                                    + tc.id()
                    );
                }

                List<Map<String, Object>> expectedRows =
                        jdbc.queryForList(tc.goldenSql());

                ComparisonOutcome outcome = compareRows(
                        expectedRows,
                        actualRows,
                        tc.orderSensitive()
                );

                matchOk = outcome.matched();

                if (matchOk) {
                    matchPass++;
                } else {
                    err = outcome.diffSummary();
                }

            } catch (Exception ex) {

                err = ex.getClass().getSimpleName()
                        + ": "
                        + ex.getMessage();

                if (EvalRuntimeGuard
                        .isNonRecoverablePlanFailure(err)) {

                    err = "[NON_RECOVERABLE] " + err;
                }
            }

            long elapsed =
                    System.currentTimeMillis() - start;

            results.add(
                    new EvalResult(
                            tc.id(),
                            tc.category(),
                            tc.question(),
                            genOk,
                            execOk,
                            matchOk,
                            elapsed,
                            generatedSql,
                            err
                    )
            );
        }

        Map<String, String> byCategory =
                summarizeByCategory(results);

        EvalReport report = new EvalReport(
                Instant.now().toString(),
                cases.size(),
                pct(genPass, cases.size()),
                pct(execPass, cases.size()),
                pct(matchPass, cases.size()),
                byCategory,
                results
        );

        printReport(
                report,
                genPass,
                execPass,
                matchPass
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

            return new ComparisonOutcome(
                    true,
                    null
            );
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

            return new ComparisonOutcome(
                    true,
                    null
            );
        }

        for (int i = 0; i < expNorm.size(); i++) {

            if (!expNorm.get(i).equals(actNorm.get(i))) {

                return new ComparisonOutcome(
                        false,
                        "First diff at row "
                                + i
                                + " | expected=["
                                + expNorm.get(i)
                                + "] vs actual=["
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
                        .setScale(
                                2,
                                RoundingMode.HALF_UP
                        )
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

    private Map<String, String> summarizeByCategory(
            List<EvalResult> results
    ) {

        Map<String, List<EvalResult>> grouped =
                results.stream()
                        .collect(
                                Collectors.groupingBy(
                                        r -> Objects.toString(
                                                r.category(),
                                                "UNKNOWN"
                                        ),
                                        LinkedHashMap::new,
                                        Collectors.toList()
                                )
                        );

        Map<String, String> summary =
                new LinkedHashMap<>();

        grouped.forEach((cat, items) -> {

            long passed = items.stream()
                    .filter(EvalResult::resultMatched)
                    .count();

            summary.put(
                    cat,
                    passed
                            + "/"
                            + items.size()
                            + " ("
                            + String.format(
                            Locale.ROOT,
                            "%.1f%%",
                            pct(
                                    (int) passed,
                                    items.size()
                            )
                    )
                            + ")"
            );
        });

        return summary;
    }

    private void printReport(
            EvalReport report,
            int gen,
            int exec,
            int match
    ) {

        System.out.println(
                "\n================ SQL ACCURACY EVAL REPORT ================"
        );

        System.out.printf(
                "Total Cases : %d%n",
                report.totalCases()
        );

        System.out.printf(
                "Generate/Plan %% : %.1f%% (%d/%d)%n",
                report.generatePassPct(),
                gen,
                report.totalCases()
        );

        System.out.printf(
                "Execution %% : %.1f%% (%d/%d)%n",
                report.executePassPct(),
                exec,
                report.totalCases()
        );

        System.out.printf(
                "Exact Match %% : %.1f%% (%d/%d)%n",
                report.exactMatchPct(),
                match,
                report.totalCases()
        );

        System.out.println(
                "---------------- BY CATEGORY -----------------------------"
        );

        report.byCategory().forEach(
                (cat, stat) ->
                        System.out.printf(
                                "%-16s : %s%n",
                                cat,
                                stat
                        )
        );

        System.out.println(
                "---------------- CASE DETAILS ----------------------------"
        );

        for (EvalResult r : report.results()) {

            System.out.printf(
                    "[%s] %-30s %-12s gen=%-5s exec=%-5s match=%-5s %6dms %s%n",
                    r.resultMatched() ? "PASS" : "FAIL",
                    r.id(),
                    r.category(),
                    r.generatedOk(),
                    r.executedOk(),
                    r.resultMatched(),
                    r.latencyMs(),
                    r.error() == null
                            ? ""
                            : "| " + r.error()
            );
        }

        System.out.println(
                "==========================================================\n"
        );
    }

    private void writeReportJson(
            EvalReport report
    ) {

        try {

            Path out = Path.of(
                    "target",
                    "sql-eval-report.json"
            );

            Files.createDirectories(
                    out.getParent()
            );

            mapper.copy()
                    .enable(
                            SerializationFeature.INDENT_OUTPUT
                    )
                    .writeValue(
                            out.toFile(),
                            report
                    );

            System.out.println(
                    "Saved detailed eval report to: "
                            + out.toAbsolutePath()
            );

        } catch (IOException ex) {

            System.err.println(
                    "Could not write eval JSON report: "
                            + ex.getMessage()
            );
        }
    }

    private double pct(
            int num,
            int den
    ) {

        return den == 0
                ? 0.0
                : (100.0 * num) / den;
    }
}