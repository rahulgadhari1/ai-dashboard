package com.bayer.ai.aidashboard.adaptive;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SchemaFuzzReplayHarnessTest {

    private final SchemaGraphService graphService = new SchemaGraphService();
    private final TemporalContractExtractor temporalExtractor = new TemporalContractExtractor();
    private final TemporalContractAdapter temporalAdapter = new TemporalContractAdapter(temporalExtractor);
    private final SqlPipelineGuard pipelineGuard = new SqlPipelineGuard();

    @ParameterizedTest
    @ValueSource(longs = {101L, 202L, 303L, 404L, 505L})
    void fuzzRandomSchemasNeverLeakAcrossFingerprintsOrAllowDml(long seed) {
        SchemaSnapshot snapshot = randomSnapshot(seed, "fp-" + seed);
        SchemaGraphService.SchemaGraph graph = graphService.build(snapshot);

        assertEquals(snapshot.fingerprint(), graph.fingerprint());

        // Verify reachability is strictly bounded by maxHops
        Set<String> zeroHop = graph.reachableTables(Set.of("t_fact_0"), 0);
        assertEquals(Set.of("t_fact_0"), zeroHop);

        ResolvedAnalyticalRequest plan = new ResolvedAnalyticalRequest(
                snapshot.connectionId(),
                snapshot.fingerprint(),
                "Top 5 entities with 30-day window",
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                false,
                null,
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of()
        );

        AnalyticalTemporalContract contract = temporalAdapter.resolve(plan);
        assertFalse(contract.requiresTimeBucketing());
        assertTrue(contract.hasLookbackWindows());

        // Cross-fingerprint mismatch must be caught as fatal
        ResolvedAnalyticalRequest wrongFpPlan = new ResolvedAnalyticalRequest(
                snapshot.connectionId(),
                "fp-stale",
                plan.originalQuestion(),
                List.of(), List.of(), List.of(), List.of(), false, null,
                List.of(), List.of(), List.of(), List.of(), List.of()
        );
        List<SqlPipelineIssue> mismatchIssues = pipelineGuard.check(
                snapshot, wrongFpPlan, contract, "SELECT 1"
        );
        assertTrue(mismatchIssues.stream().anyMatch(i -> i.code() == SqlPipelineErrorCode.SCHEMA_FINGERPRINT_MISMATCH));

        // Stacked/DML SQL must be rejected
        List<SqlPipelineIssue> dmlIssues = pipelineGuard.check(
                snapshot, plan, contract, "SELECT 1; DROP TABLE t_fact_0"
        );
        assertTrue(dmlIssues.stream().anyMatch(i -> i.code() == SqlPipelineErrorCode.STACKED_STATEMENTS));
        assertTrue(dmlIssues.stream().anyMatch(i -> i.code() == SqlPipelineErrorCode.NON_READ_ONLY));
    }

    private SchemaSnapshot randomSnapshot(long seed, String fingerprint) {
        Random rnd = new Random(seed);
        int dimCount = 2 + rnd.nextInt(3);
        List<SchemaSnapshot.TableInfo> tables = new ArrayList<>();
        List<SchemaSnapshot.ForeignKeyInfo> fks = new ArrayList<>();

        List<SchemaSnapshot.ColumnInfo> factCols = new ArrayList<>();
        factCols.add(new SchemaSnapshot.ColumnInfo("id", "BIGINT", false));
        factCols.add(new SchemaSnapshot.ColumnInfo("metric_val", "DECIMAL", false));
        factCols.add(new SchemaSnapshot.ColumnInfo("event_ts", "TIMESTAMP", false));

        for (int i = 0; i < dimCount; i++) {
            String dimTable = "t_dim_" + i;
            String fkCol = dimTable + "_id";
            factCols.add(new SchemaSnapshot.ColumnInfo(fkCol, "BIGINT", false));
            tables.add(new SchemaSnapshot.TableInfo(null, "s_" + seed, dimTable, "TABLE", List.of(
                    new SchemaSnapshot.ColumnInfo(fkCol, "BIGINT", false),
                    new SchemaSnapshot.ColumnInfo("label", "VARCHAR", false)
            )));
            fks.add(new SchemaSnapshot.ForeignKeyInfo(
                    "s_" + seed, "t_fact_0", fkCol, "s_" + seed, dimTable, fkCol, "fk_" + i
            ));
        }

        tables.add(0, new SchemaSnapshot.TableInfo(null, "s_" + seed, "t_fact_0", "TABLE", factCols));
        return new SchemaSnapshot("conn-" + seed, "PostgreSQL", fingerprint, tables, fks);
    }
}