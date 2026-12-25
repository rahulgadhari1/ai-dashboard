package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.sql.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
@RequiredArgsConstructor
public class JdbcSchemaDiscoveryService {
    private final DatabaseConnectionRegistry registry;
    public SchemaSnapshot discover(String connectionId) {
        try (Connection connection = registry.get(connectionId).getConnection()) {
            DatabaseMetaData md = connection.getMetaData();
            List<SchemaSnapshot.TableInfo> tables = new ArrayList<>();
            List<SchemaSnapshot.ForeignKeyInfo> keys = new ArrayList<>();
            try (ResultSet rs = md.getTables(connection.getCatalog(), null, "%", new String[]{"TABLE", "VIEW"})) {
                while (rs.next()) {
                    String catalog = rs.getString("TABLE_CAT"), schema = rs.getString("TABLE_SCHEM");
                    String name = rs.getString("TABLE_NAME"), type = rs.getString("TABLE_TYPE");
                    if (schema != null && (schema.equalsIgnoreCase("information_schema") || schema.equalsIgnoreCase("pg_catalog"))) continue;
                    List<SchemaSnapshot.ColumnInfo> cols = new ArrayList<>();
                    try (ResultSet cr = md.getColumns(catalog, schema, name, "%")) {
                        while (cr.next()) cols.add(new SchemaSnapshot.ColumnInfo(cr.getString("COLUMN_NAME"), cr.getString("TYPE_NAME"), cr.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls));
                    }
                    cols.sort(Comparator.comparing(SchemaSnapshot.ColumnInfo::name));
                    tables.add(new SchemaSnapshot.TableInfo(catalog, schema, name, type, List.copyOf(cols)));
                    if ("TABLE".equalsIgnoreCase(type)) {
                        try (ResultSet fk = md.getImportedKeys(catalog, schema, name)) {
                            while (fk.next()) keys.add(new SchemaSnapshot.ForeignKeyInfo(
                                fk.getString("FKTABLE_SCHEM"), fk.getString("FKTABLE_NAME"), fk.getString("FKCOLUMN_NAME"),
                                fk.getString("PKTABLE_SCHEM"), fk.getString("PKTABLE_NAME"), fk.getString("PKCOLUMN_NAME"), fk.getString("FK_NAME")));
                        } catch (SQLFeatureNotSupportedException ignored) { /* capability varies by driver */ }
                    }
                }
            }
            tables.sort(Comparator.comparing(t -> Objects.toString(t.schema(), "") + "." + t.name()));
            keys.sort(Comparator.comparing(k -> Objects.toString(k.sourceSchema(), "") + k.sourceTable() + k.sourceColumn()));
            String dialect = md.getDatabaseProductName();
            String material = dialect + "|" + md.getDatabaseMajorVersion() + "|" +
                    tables.stream().map(t -> t.catalog() + "." + t.schema() + "." + t.name() + ":" + t.type()
                            + ":" + t.columns().stream().map(c -> c.name() + ":" + c.jdbcType() + ":" + c.nullable())
                            .sorted().toList()).sorted().toList() + "|" +
                    keys.stream().map(k -> k.sourceSchema() + "." + k.sourceTable() + "." + k.sourceColumn()
                            + "->" + k.targetSchema() + "." + k.targetTable() + "." + k.targetColumn()
                            + ":" + k.keyName()).sorted().toList();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            return new SchemaSnapshot(connectionId, dialect, HexFormat.of().formatHex(hash), List.copyOf(tables), List.copyOf(keys));
        } catch (Exception e) { throw new IllegalStateException("Metadata discovery failed for " + connectionId, e); }
    }
}
