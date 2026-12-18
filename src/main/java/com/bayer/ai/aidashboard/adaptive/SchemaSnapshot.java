package com.bayer.ai.aidashboard.adaptive;

import java.util.List;

public record SchemaSnapshot(String connectionId, String dialect, String fingerprint,
                             List<TableInfo> tables, List<ForeignKeyInfo> foreignKeys) {
    public record TableInfo(String catalog, String schema, String name, String type, List<ColumnInfo> columns) {}
    public record ColumnInfo(String name, String jdbcType, boolean nullable) {}
    public record ForeignKeyInfo(String sourceSchema, String sourceTable, String sourceColumn,
                                 String targetSchema, String targetTable, String targetColumn, String keyName) {}
}
