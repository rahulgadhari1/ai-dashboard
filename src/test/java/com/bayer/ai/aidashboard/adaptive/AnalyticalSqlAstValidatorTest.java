package com.bayer.ai.aidashboard.adaptive;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnalyticalSqlAstValidatorTest {

    private final AnalyticalSqlAstValidator validator =
            new AnalyticalSqlAstValidator(new TemporalContractExtractor(), null);

    private ResolvedAnalyticalRequest plan(
            String question,
            List<ResolvedAnalyticalRequest.TimeRequirement> times,
            List<String> grain
    ) {
        return new ResolvedAnalyticalRequest(
                "default",
                "fp-1",
                question,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false,
                null,
                List.of(),
                times,
                List.of(),
                grain,
                List.of()
        );
    }

    private SchemaSnapshot snapshotWithTables(List<SchemaSnapshot.TableInfo> tables) {
        return new SchemaSnapshot(
                "default",
                "PostgreSQL",
                "fp-1",
                tables,
                List.of()
        );
    }

    private SchemaSnapshot.TableInfo table(
            String schema,
            String name,
            List<SchemaSnapshot.ColumnInfo> columns
    ) {
        return new SchemaSnapshot.TableInfo(
                null,
                schema,
                name,
                "TABLE",
                columns
        );
    }

    @Test
    void allowsLookbackSqlWithoutLiteralTimeIdentifier() {
        var plan = plan(
                "Scorecard with items under 90 days and 30-day velocity per site",
                List.of(new ResolvedAnalyticalRequest.TimeRequirement("time", "NONE", null, null)),
                List.of()
        );

        String sql = """
                WITH metrics AS (
                    SELECT site_id, SUM(qty) AS total_qty
                    FROM events
                    WHERE event_date >= CURRENT_DATE - INTERVAL '30 days'
                    GROUP BY site_id
                )
                SELECT site_id, total_qty FROM metrics
                """;

        assertDoesNotThrow(() -> validator.validate(plan, sql));
    }

    @Test
    void rejectsUnrequestedDateTruncWhenNoBucketRequested() {
        var plan = plan(
                "Total revenue by account",
                List.of(),
                List.of()
        );

        String sql = """
                SELECT DATE_TRUNC('month', created_at) AS m, SUM(amount) AS total
                FROM invoices
                GROUP BY 1
                """;

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> validator.validate(plan, sql)
        );
        assertTrue(ex.getMessage().contains("Unrequested time bucketing"));
    }

    @Test
    void allowsCaseExpressionExpiryPredicateWithoutTimeBucketing() {
        var plan = plan(
                "Fulfillment risk scorecard per warehouse",
                List.of(new ResolvedAnalyticalRequest.TimeRequirement("time", "NONE", null, null)),
                List.of()
        );

        String sql = """
                SELECT
                    warehouse_id,
                    SUM(CASE WHEN expiry_date <= CURRENT_DATE + INTERVAL '90 days' THEN stock_on_hand ELSE 0 END) AS near_expiry_stock
                FROM inventory
                GROUP BY warehouse_id
                """;

        assertDoesNotThrow(() -> validator.validate(plan, sql));
    }

    @Test
    void rejectsUnknownQualifiedColumnAgainstSnapshot() {
        var plan = plan(
                "Stock scorecard per warehouse",
                List.of(),
                List.of()
        );

        SchemaSnapshot snapshot = snapshotWithTables(List.of(
                table(
                        "public",
                        "inventory",
                        List.of(
                                new SchemaSnapshot.ColumnInfo("warehouse_id", "INTEGER", false),
                                new SchemaSnapshot.ColumnInfo("stock_on_hand", "NUMERIC", true)
                        )
                )
        ));

        String sql = """
                SELECT inventory.warehouse_id, inventory.nonexistent_col
                FROM public.inventory
                """;

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> validator.validate(plan, null, snapshot, sql)
        );
        assertTrue(ex.getMessage().contains("Unknown column reference inventory.nonexistent_col"));
    }

    @Test
    void allowsCteAliasQualifiedColumnsAgainstSnapshot() {
        var plan = plan(
                "Stock scorecard per warehouse",
                List.of(),
                List.of()
        );

        SchemaSnapshot snapshot = snapshotWithTables(List.of(
                table(
                        "public",
                        "inventory",
                        List.of(
                                new SchemaSnapshot.ColumnInfo("warehouse_id", "INTEGER", false),
                                new SchemaSnapshot.ColumnInfo("stock_on_hand", "NUMERIC", true)
                        )
                )
        ));

        String sql = """
                WITH inv_agg AS (
                    SELECT warehouse_id, SUM(stock_on_hand) AS total_stock
                    FROM public.inventory
                    GROUP BY warehouse_id
                )
                SELECT inv_agg.warehouse_id, inv_agg.total_stock
                FROM inv_agg
                """;

        assertDoesNotThrow(() -> validator.validate(plan, null, snapshot, sql));
    }
}