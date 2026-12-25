package com.bayer.ai.aidashboard.adaptive;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class SchemaColumnAllowlistProvider {

    private static final Pattern ALIAS_DOT_COL =
            Pattern.compile("\\b([a-zA-Z_][a-zA-Z0-9_]*)\\.([a-zA-Z_][a-zA-Z0-9_]*)\\b");
    private static final Pattern UNKNOWN_COL_MSG =
            Pattern.compile("Unknown column reference\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\.([a-zA-Z_][a-zA-Z0-9_]*)\\s*\\(table\\s+([a-zA-Z0-9_.-]+)\\)",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern UNVERIFIED_JOIN_MSG =
            Pattern.compile("Unverified join predicate:\\s*([^|;\\n]+)", Pattern.CASE_INSENSITIVE);

    private final JdbcTemplate jdbcTemplate;

    public SchemaColumnAllowlistProvider(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public record SchemaSnapshot(
            Map<String, Set<String>> columnsByTable,
            Set<String> allowedJoinEdges
    ) {}

    public record RepairConstraints(
            Set<String> forbiddenColumns,
            Set<String> forbiddenJoinPredicates,
            Map<String, Set<String>> forbiddenColumnsByTable
    ) {}

    public SchemaSnapshot introspect(String schemaName, Set<String> candidateTables) {
        String effectiveSchema = (schemaName == null || schemaName.isBlank()) ? "public" : schemaName.trim();
        Set<String> normalizedFilter = candidateTables == null
                ? Set.of()
                : candidateTables.stream()
                .map(this::normalizeTableKey)
                .collect(Collectors.toSet());

        Map<String, Set<String>> columnsByTable = new LinkedHashMap<>();
        Set<String> fkEdges = new TreeSet<>();

        jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) conn -> {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet cols = meta.getColumns(null, effectiveSchema, "%", "%")) {
                while (cols.next()) {
                    String table = cols.getString("TABLE_NAME");
                    String col = cols.getString("COLUMN_NAME");
                    if (table == null || col == null) {
                        continue;
                    }
                    String key = normalizeTableKey(table);
                    if (!normalizedFilter.isEmpty() && !normalizedFilter.contains(key)) {
                        continue;
                    }
                    columnsByTable.computeIfAbsent(key, k -> new TreeSet<>()).add(col.toLowerCase(Locale.ROOT));
                }
            }

            for (String tableKey : columnsByTable.keySet()) {
                collectForeignKeys(meta, effectiveSchema, tableKey, fkEdges);
            }
            return null;
        });

        return new SchemaSnapshot(
                Collections.unmodifiableMap(columnsByTable),
                Collections.unmodifiableSet(fkEdges)
        );
    }

    private void collectForeignKeys(DatabaseMetaData meta, String schema, String tableKey, Set<String> fkEdges)
            throws SQLException {
        try (ResultSet fks = meta.getImportedKeys(null, schema, tableKey)) {
            while (fks.next()) {
                String fkTable = normalizeTableKey(fks.getString("FKTABLE_NAME"));
                String fkCol = safeLower(fks.getString("FKCOLUMN_NAME"));
                String pkTable = normalizeTableKey(fks.getString("PKTABLE_NAME"));
                String pkCol = safeLower(fks.getString("PKCOLUMN_NAME"));
                if (!fkTable.isEmpty() && !fkCol.isEmpty() && !pkTable.isEmpty() && !pkCol.isEmpty()) {
                    String a = fkTable + "." + fkCol;
                    String b = pkTable + "." + pkCol;
                    fkEdges.add(a.compareTo(b) <= 0 ? (a + " = " + b) : (b + " = " + a));
                }
            }
        }
    }

    public RepairConstraints extractConstraints(List<String> priorFailureReasons, Map<String, String> aliasToTable) {
        Set<String> forbiddenCols = new TreeSet<>();
        Set<String> forbiddenJoins = new TreeSet<>();
        Map<String, Set<String>> byTable = new LinkedHashMap<>();

        if (priorFailureReasons == null) {
            return new RepairConstraints(Set.of(), Set.of(), Map.of());
        }

        Map<String, String> normalizedAliases = new LinkedHashMap<>();
        if (aliasToTable != null) {
            aliasToTable.forEach((k, v) -> normalizedAliases.put(safeLower(k), normalizeTableKey(v)));
        }

        for (String reason : priorFailureReasons) {
            if (reason == null || reason.isBlank()) {
                continue;
            }
            Matcher unk = UNKNOWN_COL_MSG.matcher(reason);
            while (unk.find()) {
                String alias = safeLower(unk.group(1));
                String col = safeLower(unk.group(2));
                String table = normalizeTableKey(unk.group(3));
                forbiddenCols.add(table + "." + col);
                byTable.computeIfAbsent(table, k -> new TreeSet<>()).add(col);
            }

            Matcher join = UNVERIFIED_JOIN_MSG.matcher(reason);
            while (join.find()) {
                String predicate = join.group(1).trim();
                forbiddenJoins.add(canonicalizePredicate(predicate, normalizedAliases));
                Matcher refs = ALIAS_DOT_COL.matcher(predicate);
                while (refs.find()) {
                    String alias = safeLower(refs.group(1));
                    String col = safeLower(refs.group(2));
                    String mappedTable = normalizedAliases.get(alias);
                    if (mappedTable != null && !mappedTable.isBlank()) {
                        forbiddenCols.add(mappedTable + "." + col);
                    }
                }
            }
        }

        return new RepairConstraints(
                Collections.unmodifiableSet(forbiddenCols),
                Collections.unmodifiableSet(forbiddenJoins),
                Collections.unmodifiableMap(byTable)
        );
    }

    public String formatAllowlistBlock(SchemaSnapshot snapshot) {
        if (snapshot == null || snapshot.columnsByTable().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("ALLOWED_TABLE_COLUMNS (ONLY use columns listed per table; never invent FK columns):\n");
        snapshot.columnsByTable().forEach((table, cols) ->
                sb.append("- ").append(table).append(": [").append(String.join(", ", cols)).append("]\n"));
        if (!snapshot.allowedJoinEdges().isEmpty()) {
            sb.append("VERIFIED_FK_EDGES:\n");
            snapshot.allowedJoinEdges().forEach(edge -> sb.append("- ").append(edge).append('\n'));
        }
        return sb.toString().trim();
    }

    private String canonicalizePredicate(String predicate, Map<String, String> aliasToTable) {
        Matcher m = ALIAS_DOT_COL.matcher(predicate);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String alias = safeLower(m.group(1));
            String col = safeLower(m.group(2));
            String table = aliasToTable.getOrDefault(alias, alias);
            m.appendReplacement(out, Matcher.quoteReplacement(table + "." + col));
        }
        m.appendTail(out);
        return out.toString().replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeTableKey(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.trim().toLowerCase(Locale.ROOT);
        int dot = cleaned.lastIndexOf('.');
        return dot >= 0 ? cleaned.substring(dot + 1) : cleaned;
    }

    private String safeLower(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }
}