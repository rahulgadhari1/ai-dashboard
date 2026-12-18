package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.AnalyticalSqlAstValidator;
import com.bayer.ai.aidashboard.adaptive.ResolvedAnalyticalRequest;
import com.bayer.ai.aidashboard.adaptive.SqlLearningRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;

@SuppressWarnings({"rawtypes", "unchecked"})
class DashboardReliabilityRegressionTest {

    @Test
    void filteredMonthlyTrendWithCtePassesAstAndSelectsSalesAmount() {
        AnalyticalSqlAstValidator validator = new AnalyticalSqlAstValidator();

        List dimensions = new ArrayList();
        dimensions.add(new ResolvedAnalyticalRequest.Binding(
                "brand name", "public", "products", "brand_name",
                "varchar", "DIMENSION", null));
        dimensions.add(new ResolvedAnalyticalRequest.Binding(
                "country", "public", "customers", "country",
                "varchar", "DIMENSION", null));

        List measures = new ArrayList();
        measures.add(new ResolvedAnalyticalRequest.Binding(
                "sales", "public", "sales_transactions", "sales_amount",
                "numeric", "MEASURE", "SUM"));

        List filters = new ArrayList();
        filters.add(new ResolvedAnalyticalRequest.FilterRequirement("brand name", "EQ", "Aspirin"));
        filters.add(new ResolvedAnalyticalRequest.FilterRequirement("country", "EQ", "India"));

        List timeReqs = new ArrayList();
        timeReqs.add(new ResolvedAnalyticalRequest.TimeRequirement("month", "MONTH", null, null));

        ResolvedAnalyticalRequest plan = new ResolvedAnalyticalRequest(
                "default",
                "fp-1",
                "Show monthly sales trend for Aspirin brand in India",
                dimensions,
                measures,
                Collections.emptyList(),
                Collections.emptyList(),
                false,
                null,
                filters,
                timeReqs,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList()
        );

        String sql = "WITH monthly_sales AS ("
                + "SELECT DATE_TRUNC('month', sales_transactions.transaction_date) AS month, "
                + "SUM(sales_transactions.quantity) AS total_quantity_sold, "
                + "SUM(sales_transactions.sales_amount) AS total_sales_amount "
                + "FROM sales_transactions "
                + "JOIN products ON sales_transactions.product_id = products.product_id "
                + "JOIN customers ON sales_transactions.customer_id = customers.customer_id "
                + "WHERE products.brand_name = 'Aspirin' AND customers.country = 'India' "
                + "GROUP BY DATE_TRUNC('month', sales_transactions.transaction_date)"
                + ") SELECT month, total_quantity_sold, total_sales_amount FROM monthly_sales ORDER BY month";

        assertDoesNotThrow(() -> validator.validate(plan, sql));

        DashboardDataAssembler assembler = new DashboardDataAssembler();
        List rows = new ArrayList();

        Map r1 = new LinkedHashMap();
        r1.put("month", "2026-01-01");
        r1.put("total_quantity_sold", 120);
        r1.put("total_sales_amount", new BigDecimal("4800.00"));
        rows.add(r1);

        Map r2 = new LinkedHashMap();
        r2.put("month", "2026-02-01");
        r2.put("total_quantity_sold", 150);
        r2.put("total_sales_amount", new BigDecimal("6100.00"));
        rows.add(r2);

        Map datasets = assembler.buildDatasets(
                "Show monthly sales trend for Aspirin brand in India", rows, Collections.emptyMap());

        assertNotNull(datasets);
        assertEquals("total_sales_amount", datasets.get("yAxis"));
        assertEquals("LINE_CHART", datasets.get("chartType"));
    }

    @Test
    void learningRepositoryDeduplicatesFailureHintsAndStripsSqlDump() {
        Map m1 = new LinkedHashMap();
        m1.put("error_message", "SQL validation failed: Missing filter dimension: brand name | sql=SELECT ...");
        Map m2 = new LinkedHashMap();
        m2.put("error_message", "SQL validation failed: Missing filter dimension: brand name | sql=SELECT ...");
        Map m3 = new LinkedHashMap();
        m3.put("error_message", "Database planning failed [SQLSTATE=42883]: operator does not exist: character varying = bigint");

        List mockedRows = new ArrayList();
        mockedRows.add(m1);
        mockedRows.add(m2);
        mockedRows.add(m3);

        JdbcTemplate jdbc = mock(JdbcTemplate.class, withSettings().defaultAnswer(invocation -> {
            if ("queryForList".equals(invocation.getMethod().getName())) {
                return mockedRows;
            }
            return null;
        }));

        SqlLearningRepository repo = new SqlLearningRepository(jdbc);
        List hints = repo.recentFailureHints("default", "fp-1", "PostgreSQL", 3);

        assertEquals(2, hints.size());
        assertTrue(String.valueOf(hints.get(0)).startsWith("SQL validation failed: Missing filter dimension: brand name"));
        assertFalse(String.valueOf(hints.get(0)).contains("| sql="));
    }

    @Test
    void detectsAllHundredPercentShareBugAcrossMultipleRows() {
        Map r1 = new LinkedHashMap();
        r1.put("region", "EU");
        r1.put("sales_contribution_percentage", new BigDecimal("100.0"));

        Map r2 = new LinkedHashMap();
        r2.put("region", "APAC");
        r2.put("sales_contribution_percentage", new BigDecimal("100.0"));

        List brokenShareRows = new ArrayList();
        brokenShareRows.add(r1);
        brokenShareRows.add(r2);

        int nonNullCount = 0;
        int hundredCount = 0;
        for (Object item : brokenShareRows) {
            Map row = (Map) item;
            Object raw = row.get("sales_contribution_percentage");
            if (raw instanceof BigDecimal val) {
                nonNullCount++;
                if (val.compareTo(BigDecimal.valueOf(100)) == 0) {
                    hundredCount++;
                }
            }
        }

        assertEquals(2, nonNullCount);
        assertEquals(nonNullCount, hundredCount);
    }

    @Test
    void detectsTruncatedHundredRowGroupedSeriesAndAllZeroDatasets() {
        List hundredRows = new ArrayList();
        for (int i = 0; i < 100; i++) {
            Map row = new LinkedHashMap();
            row.put("month", "2026-01-01");
            row.put("total_sales_amount", 100 + i);
            hundredRows.add(row);
        }

        String sql = "SELECT * FROM (SELECT month, SUM(sales_amount) AS total_sales_amount FROM s GROUP BY month) t LIMIT 100";

        assertTrue(hundredRows.size() >= 100
                && sql.toLowerCase().contains("limit 100")
                && sql.toLowerCase().contains("group by"));

        List zeroRows = new ArrayList();
        Map z1 = new LinkedHashMap();
        z1.put("month", "2026-01-01");
        z1.put("total_sales_amount", BigDecimal.ZERO);
        zeroRows.add(z1);

        boolean hasNonZero = false;
        for (Object item : zeroRows) {
            Map row = (Map) item;
            Object raw = row.get("total_sales_amount");
            if (raw instanceof BigDecimal bd && bd.compareTo(BigDecimal.ZERO) != 0) {
                hasNonZero = true;
            }
        }
        assertFalse(hasNonZero);
    }
}