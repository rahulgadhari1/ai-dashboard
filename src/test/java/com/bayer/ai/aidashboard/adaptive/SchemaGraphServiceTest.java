package com.bayer.ai.aidashboard.adaptive;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SchemaGraphServiceTest {

    private final SchemaGraphService service = new SchemaGraphService();

    @Test
    void classifiesRolesAndComputesReachabilityOnNonDomainSchema() {
        SchemaSnapshot snapshot = new SchemaSnapshot(
                "default",
                "PostgreSQL",
                "fp-saas-1",
                List.of(
                        new SchemaSnapshot.TableInfo(null, "public", "invoices", "TABLE", List.of(
                                new SchemaSnapshot.ColumnInfo("invoice_id", "BIGINT", false),
                                new SchemaSnapshot.ColumnInfo("tenant_id", "BIGINT", false),
                                new SchemaSnapshot.ColumnInfo("plan_id", "BIGINT", false),
                                new SchemaSnapshot.ColumnInfo("amount_usd", "DECIMAL", false),
                                new SchemaSnapshot.ColumnInfo("issued_at", "TIMESTAMP", false)
                        )),
                        new SchemaSnapshot.TableInfo(null, "public", "tenants", "TABLE", List.of(
                                new SchemaSnapshot.ColumnInfo("tenant_id", "BIGINT", false),
                                new SchemaSnapshot.ColumnInfo("tenant_name", "VARCHAR", false)
                        )),
                        new SchemaSnapshot.TableInfo(null, "public", "plans", "TABLE", List.of(
                                new SchemaSnapshot.ColumnInfo("plan_id", "BIGINT", false),
                                new SchemaSnapshot.ColumnInfo("tier", "VARCHAR", false)
                        )),
                        new SchemaSnapshot.TableInfo(null, "public", "regions", "TABLE", List.of(
                                new SchemaSnapshot.ColumnInfo("region_id", "BIGINT", false),
                                new SchemaSnapshot.ColumnInfo("region_name", "VARCHAR", false)
                        ))
                ),
                List.of(
                        new SchemaSnapshot.ForeignKeyInfo("public", "invoices", "tenant_id", "public", "tenants", "tenant_id", "fk_inv_tenant"),
                        new SchemaSnapshot.ForeignKeyInfo("public", "invoices", "plan_id", "public", "plans", "plan_id", "fk_inv_plan"),
                        new SchemaSnapshot.ForeignKeyInfo("public", "tenants", "region_id", "public", "regions", "region_id", "fk_tenant_region")
                )
        );

        SchemaGraphService.SchemaGraph graph = service.build(snapshot);

        assertEquals(SchemaGraphService.TableRole.FACT_CANDIDATE, graph.profiles().get("invoices").role());
        assertEquals(SchemaGraphService.TableRole.DIMENSION_CANDIDATE, graph.profiles().get("tenants").role());

        Set<String> oneHop = graph.reachableTables(Set.of("invoices"), 1);
        assertTrue(oneHop.containsAll(Set.of("invoices", "tenants", "plans")));
        assertFalse(oneHop.contains("regions"));

        Set<String> twoHops = graph.reachableTables(Set.of("invoices"), 2);
        assertTrue(twoHops.contains("regions"));

        List<SchemaGraphService.JoinEdge> path = graph.shortestPath("invoices", "regions");
        assertEquals(2, path.size());
        assertEquals("invoices", path.get(0).fromTable());
        assertEquals("regions", path.get(1).toTable());
    }

    @Test
    void handlesEmptyOrNullSnapshotSafely() {
        SchemaGraphService.SchemaGraph empty = service.build(null);
        assertTrue(empty.profiles().isEmpty());
        assertTrue(empty.adjacency().isEmpty());
        assertTrue(empty.reachableTables(Set.of("any_table"), 2).contains("any_table"));
    }
}