package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.ColumnRole;
import com.bayer.ai.aidashboard.model.ForeignKeyRelation;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** PostgreSQL metadata catalog. Public legacy APIs remain available. */
@Service
@RequiredArgsConstructor
@Slf4j
public class SchemaMetadataService {
    private final JdbcTemplate jdbcTemplate;

    @Getter private final Set<String> tables = ConcurrentHashMap.newKeySet();
    /** Legacy unqualified PK names, maintained for existing callers. */
    @Getter private final Set<String> primaryKeys = ConcurrentHashMap.newKeySet();
    @Getter private final Set<String> allColumns = ConcurrentHashMap.newKeySet();
    @Getter private final List<ForeignKeyRelation> relationships = Collections.synchronizedList(new ArrayList<>());
    @Getter private final Map<String, Set<String>> tableColumns = new ConcurrentHashMap<>();
    @Getter private final Map<String, Set<String>> tablePrimaryKeys = new ConcurrentHashMap<>();
    @Getter private final Map<String, Map<String, ColumnRole>> tableColumnRoles = new ConcurrentHashMap<>();
    @Getter private final Map<String, Map<String, String>> tableColumnTypes = new ConcurrentHashMap<>();
    private final Map<String, ColumnRole> columnRoleCache = new ConcurrentHashMap<>();
    private volatile String activeSchema = "public";

    @PostConstruct
    public void initializeMetadata() { refreshMetadataCache(); }

    public synchronized void refreshMetadataCache() {
        log.info("Refreshing schema metadata cache");
        Catalog catalog = jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Catalog>) this::readCatalog);
        if (catalog == null) throw new IllegalStateException("Database metadata unavailable");
        tables.clear(); tables.addAll(catalog.tables);
        primaryKeys.clear(); primaryKeys.addAll(catalog.primaryKeys);
        allColumns.clear(); allColumns.addAll(catalog.allColumns);
        tableColumns.clear(); tableColumns.putAll(catalog.tableColumns);
        tablePrimaryKeys.clear(); tablePrimaryKeys.putAll(catalog.tablePrimaryKeys);
        tableColumnRoles.clear(); tableColumnRoles.putAll(catalog.tableColumnRoles);
        tableColumnTypes.clear(); tableColumnTypes.putAll(catalog.tableColumnTypes);
        synchronized (relationships) { relationships.clear(); relationships.addAll(catalog.relationships); }
        columnRoleCache.clear();
        for (Map.Entry<String, Map<String, ColumnRole>> entry : tableColumnRoles.entrySet())
            for (Map.Entry<String, ColumnRole> col : entry.getValue().entrySet())
                columnRoleCache.merge(col.getKey(), col.getValue(), (a, b) -> a == b ? a : ColumnRole.DIMENSION);
        activeSchema = catalog.schema;
        log.info("Metadata loaded: schema={}, tables={}, columns={}, relations={}",
                activeSchema, tables.size(), allColumns.size(), relationships.size());
    }

    private Catalog readCatalog(Connection connection) throws SQLException {
        Catalog c = new Catalog();
        String schema = connection.getSchema();
        c.schema = schema == null || schema.isBlank() ? "public" : schema;
        DatabaseMetaData md = connection.getMetaData();
        Map<String, Set<String>> fkColumns = new HashMap<>();
        try (ResultSet rs = md.getTables(connection.getCatalog(), c.schema, "%", new String[]{"TABLE", "VIEW"})) {
            while (rs.next()) {
                String name = normalize(rs.getString("TABLE_NAME"));
                if (!safe(name)) continue;
                c.tables.add(name);
                c.tableColumns.put(name, new HashSet<>());
                c.tableColumnTypes.put(name, new HashMap<>());
                c.tablePrimaryKeys.put(name, new HashSet<>());
                try (ResultSet cols = md.getColumns(connection.getCatalog(), c.schema, name, "%")) {
                    while (cols.next()) {
                        String column = normalize(cols.getString("COLUMN_NAME"));
                        if (!safe(column)) continue;
                        c.tableColumns.get(name).add(column);
                        c.allColumns.add(column);
                        c.tableColumnTypes.get(name).put(column, cols.getString("TYPE_NAME"));
                    }
                }
                try (ResultSet keys = md.getPrimaryKeys(connection.getCatalog(), c.schema, name)) {
                    while (keys.next()) {
                        String column = normalize(keys.getString("COLUMN_NAME"));
                        c.tablePrimaryKeys.get(name).add(column);
                        c.primaryKeys.add(column);
                    }
                }
            }
        }
        for (String name : c.tables) {
            try (ResultSet rs = md.getImportedKeys(connection.getCatalog(), c.schema, name)) {
                // Legacy ForeignKeyRelation supports one column only. Do not split composite keys.
                Map<String, List<ForeignKeyRelation>> grouped = new LinkedHashMap<>();
                Map<String, Integer> groupSizes = new HashMap<>();
                while (rs.next()) {
                    String targetSchema = rs.getString("PKTABLE_SCHEM");
                    String target = normalize(rs.getString("PKTABLE_NAME"));
                    if (!c.schema.equalsIgnoreCase(targetSchema) || !c.tables.contains(target)) continue;
                    String fk = normalize(rs.getString("FKCOLUMN_NAME"));
                    String pk = normalize(rs.getString("PKCOLUMN_NAME"));
                    String constraint = rs.getString("FK_NAME");
                    String key = constraint == null ? name + ":" + target + ":" + fk : name + ":" + constraint;
                    grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(
                            ForeignKeyRelation.builder().sourceTable(name).sourceColumn(fk)
                                    .targetTable(target).targetColumn(pk).build());
                    groupSizes.merge(key, 1, Integer::sum);
                    fkColumns.computeIfAbsent(name, k -> new HashSet<>()).add(fk);
                }
                for (Map.Entry<String, List<ForeignKeyRelation>> group : grouped.entrySet()) {
                    if (groupSizes.get(group.getKey()) == 1) c.relationships.add(group.getValue().get(0));
                    else log.warn("Skipping composite FK {}: legacy relation model cannot represent it safely", group.getKey());
                }
            }
        }
        for (String table : c.tables) {
            Map<String, ColumnRole> roles = new HashMap<>();
            for (String column : c.tableColumns.get(table)) {
                String type = normalize(c.tableColumnTypes.get(table).get(column));
                roles.put(column, inferRole(column, type, c.tablePrimaryKeys.get(table).contains(column),
                        fkColumns.getOrDefault(table, Set.of()).contains(column)));
            }
            c.tableColumnRoles.put(table, roles);
        }
        return c;
    }

    private ColumnRole inferRole(String column, String type, boolean pk, boolean fk) {
        if (pk || fk) return ColumnRole.IDENTIFIER;
        if (type.contains("date") || type.contains("time")) return ColumnRole.TIME;
        boolean numeric = type.matches(".*(int|numeric|decimal|double|float|real|money).*" );
        if (!numeric) return ColumnRole.DIMENSION;
        if (column.matches("(?i).*(amount|revenue|sales|quantity|volume|spend|cost|profit|stock|units|clicks|impressions|conversions).*"))
            return ColumnRole.METRIC;
        return ColumnRole.NUMERIC_DIMENSION;
    }

    public ColumnRole getCachedRole(String columnName) {
        return columnName == null ? null : columnRoleCache.get(normalize(columnName));
    }
    public ColumnRole getCachedRole(String table, String column) {
        return tableColumnRoles.getOrDefault(normalize(table), Map.of()).get(normalize(column));
    }
    public boolean tableExists(String tableName) { return tableName != null && tables.contains(normalize(tableName)); }
    public boolean columnExists(String table, String column) {
        return table != null && column != null && tableColumns.getOrDefault(normalize(table), Set.of()).contains(normalize(column));
    }
    public Set<String> getColumnsForTable(String table) {
        return Set.copyOf(tableColumns.getOrDefault(normalize(table), Set.of()));
    }
    public Set<String> findColumnOwners(String column) {
        if (column == null) return Set.of();
        Set<String> owners = new TreeSet<>();
        for (Map.Entry<String, Set<String>> entry : tableColumns.entrySet())
            if (entry.getValue().contains(normalize(column))) owners.add(entry.getKey());
        return owners;
    }
    public String buildMetadataPrompt() {
        StringBuilder sb = new StringBuilder("DATABASE SCHEMA: ").append(activeSchema).append('\n');
        for (String table : new TreeSet<>(tables)) {
            sb.append("TABLE ").append(table).append('\n');
            for (String column : new TreeSet<>(tableColumns.getOrDefault(table, Set.of()))) {
                sb.append(" - ").append(column).append(" : ")
                        .append(tableColumnTypes.getOrDefault(table, Map.of()).getOrDefault(column, "unknown"))
                        .append(" [").append(getCachedRole(table, column)).append("]\n");
            }
        }
        sb.append("VERIFIED SINGLE-COLUMN FOREIGN KEYS:\n");
        synchronized (relationships) {
            relationships.stream().sorted(Comparator.comparing(ForeignKeyRelation::joinExpression))
                    .forEach(r -> sb.append(" - ").append(r.joinExpression()).append('\n'));
        }
        sb.append("Use only listed physical objects and verified join predicates. ")
                .append("CTEs are logical relations. Aggregate independent fact sources before joining. ")
                .append("Never invent tables, columns or foreign keys. PostgreSQL SELECT only.\n");
        return sb.toString();
    }
    public String buildJoinMetadataPrompt(JoinGraphService joinGraphService) {
        return buildMetadataPrompt() + "\n" + joinGraphService.buildJoinGuidancePrompt();
    }
    private String normalize(String value) { return value == null ? "" : value.toLowerCase(Locale.ROOT).trim(); }
    private boolean safe(String value) { return value != null && value.matches("[a-z_][a-z_0-9]*"); }
    private static final class Catalog {
        String schema;
        final Set<String> tables = new HashSet<>(), primaryKeys = new HashSet<>(), allColumns = new HashSet<>();
        final Map<String, Set<String>> tableColumns = new HashMap<>(), tablePrimaryKeys = new HashMap<>();
        final Map<String, Map<String, ColumnRole>> tableColumnRoles = new HashMap<>();
        final Map<String, Map<String, String>> tableColumnTypes = new HashMap<>();
        final List<ForeignKeyRelation> relationships = new ArrayList<>();
    }
}
