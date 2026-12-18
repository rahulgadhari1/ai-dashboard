package com.bayer.ai.aidashboard.adaptive;

import com.bayer.ai.aidashboard.service.SqlSafetyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class SnapshotSqlValidationGatewayTest {
    private SqlSafetyService safety;
    private SnapshotSqlValidationGateway gateway;
    private SchemaSnapshot snapshot;
    @BeforeEach void setup() {
        safety = mock(SqlSafetyService.class);
        when(safety.validateAndFix(anyString())).thenAnswer(i -> i.getArgument(0));
        gateway = new SnapshotSqlValidationGateway(safety);
        snapshot = new SchemaSnapshot("default", "PostgreSQL", "fp1",
            List.of(new SchemaSnapshot.TableInfo(null, "public", "products", "TABLE",
                List.of(new SchemaSnapshot.ColumnInfo("id", "integer", false)))), List.of());
    }
    @Test void acceptsVerifiedPhysicalTable() {
        assertDoesNotThrow(() -> gateway.validate("default", snapshot, "SELECT id FROM products"));
    }
    @Test void rejectsUnknownPhysicalTable() {
        assertThrows(IllegalArgumentException.class,
            () -> gateway.validate("default", snapshot, "SELECT id FROM unknown_table"));
    }
    @Test void rejectsNonSelectAndStatementSeparator() {
        assertThrows(IllegalArgumentException.class,
            () -> gateway.validate("default", snapshot, "DELETE FROM products"));
        assertThrows(IllegalArgumentException.class,
            () -> gateway.validate("default", snapshot, "SELECT 1; SELECT 2"));
    }
    @Test void rejectsSafetyRewrites() {
        when(safety.validateAndFix("SELECT id FROM products"))
            .thenReturn("SELECT id FROM products LIMIT 100");
        assertThrows(IllegalArgumentException.class,
            () -> gateway.validate("default", snapshot, "SELECT id FROM products"));
    }
}
