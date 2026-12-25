package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Purely structural schema graph built from SchemaSnapshot metadata.
 * No table names, column names, or domain vocabulary are hardcoded.
 */
@Service
public class SchemaGraphService {

    public enum TableRole {
        FACT_CANDIDATE,
        DIMENSION_CANDIDATE,
        BRIDGE_CANDIDATE,
        STANDALONE
    }

    public record JoinEdge(
            String fromTable,
            String fromColumn,
            String toTable,
            String toColumn
    ) {}

    public record TableProfile(
            String schema,
            String table,
            TableRole role,
            int outgoingFkCount,
            int incomingFkCount,
            List<String> temporalColumns,
            List<String> numericColumns,
            List<String> categoricalColumns
    ) {}

    public record SchemaGraph(
            String fingerprint,
            Map<String, TableProfile> profiles,
            Map<String, List<JoinEdge>> adjacency
    ) {
        public Set<String> reachableTables(Set<String> seedTables, int maxHops) {
            if (seedTables == null || seedTables.isEmpty() || maxHops <= 0) {
                return seedTables == null ? Set.of() : new LinkedHashSet<>(seedTables);
            }
            Set<String> visited = new LinkedHashSet<>();
            Deque queue = new ArrayDeque<>();
            for (String seed : seedTables) {
                String norm = norm(seed);
                if (!norm.isBlank() && visited.add(norm)) {
                    queue.add(Map.entry(norm, 0));
                }
            }
            while (!queue.isEmpty()) {
                Map.Entry<String, Integer> current = (Map.Entry<String, Integer>) queue.poll();
                String table = current.getKey();
                int depth = current.getValue();
                if (depth >= maxHops) {
                    continue;
                }
                for (JoinEdge edge : adjacency.getOrDefault(table, List.of())) {
                    String next = norm(edge.toTable());
                    if (visited.add(next)) {
                        queue.add(Map.entry(next, depth + 1));
                    }
                }
            }
            return visited;
        }

        public List<JoinEdge> shortestPath(String fromTable, String toTable) {
            String start = norm(fromTable);
            String target = norm(toTable);
            if (start.isBlank() || target.isBlank() || start.equals(target)) {
                return List.of();
            }
            Map<String, JoinEdge> parentEdge = new HashMap<>();
            Set<String> visited = new HashSet<>();
            Deque<String> queue = new ArrayDeque<>();
            visited.add(start);
            queue.add(start);

            while (!queue.isEmpty()) {
                String curr = queue.poll();
                for (JoinEdge edge : adjacency.getOrDefault(curr, List.of())) {
                    String next = norm(edge.toTable());
                    if (visited.add(next)) {
                        parentEdge.put(next, edge);
                        if (next.equals(target)) {
                            List<JoinEdge> path = new ArrayList<>();
                            String node = target;
                            while (parentEdge.containsKey(node)) {
                                JoinEdge e = parentEdge.get(node);
                                path.add(e);
                                node = norm(e.fromTable());
                            }
                            Collections.reverse(path);
                            return path;
                        }
                        queue.add(next);
                    }
                }
            }
            return List.of();
        }

        public List<String> temporalColumnsFor(Set<String> tables) {
            List<String> out = new ArrayList<>();
            for (String t : tables) {
                TableProfile profile = profiles.get(norm(t));
                if (profile != null) {
                    for (String col : profile.temporalColumns()) {
                        out.add(profile.table() + "." + col);
                    }
                }
            }
            return out;
        }
    }

    public SchemaGraph build(SchemaSnapshot snapshot) {
        if (snapshot == null || snapshot.tables() == null) {
            return new SchemaGraph("", Map.of(), Map.of());
        }

        Map<String, List<JoinEdge>> adjacency = new LinkedHashMap<>();
        Set<String> seenNames = new HashSet<>();
        for (var table : snapshot.tables()) {
            if (table.name() != null && !seenNames.add(norm(table.name())))
                throw new IllegalArgumentException("Ambiguous unqualified table name across schemas: " + table.name());
        }
        Map<String, Integer> outgoing = new HashMap<>();
        Map<String, Integer> incoming = new HashMap<>();

        if (snapshot.foreignKeys() != null) {
            for (var fk : snapshot.foreignKeys()) {
                String src = norm(fk.sourceTable());
                String tgt = norm(fk.targetTable());
                if (fk.sourceColumn() == null || fk.targetColumn() == null ||
                        !seenNames.contains(src) || !seenNames.contains(tgt)) continue;
                boolean sourceValid = snapshot.tables().stream().filter(t -> src.equals(norm(t.name())))
                        .anyMatch(t -> t.columns() != null && t.columns().stream()
                                .anyMatch(c -> norm(c.name()).equals(norm(fk.sourceColumn()))));
                boolean targetValid = snapshot.tables().stream().filter(t -> tgt.equals(norm(t.name())))
                        .anyMatch(t -> t.columns() != null && t.columns().stream()
                                .anyMatch(c -> norm(c.name()).equals(norm(fk.targetColumn()))));
                if (!sourceValid || !targetValid) continue;
                if (src.isBlank() || tgt.isBlank()) {
                    continue;
                }
                outgoing.merge(src, 1, Integer::sum);
                incoming.merge(tgt, 1, Integer::sum);

                adjacency.computeIfAbsent(src, k -> new ArrayList<>())
                        .add(new JoinEdge(fk.sourceTable(), fk.sourceColumn(), fk.targetTable(), fk.targetColumn()));
                adjacency.computeIfAbsent(tgt, k -> new ArrayList<>())
                        .add(new JoinEdge(fk.targetTable(), fk.targetColumn(), fk.sourceTable(), fk.sourceColumn()));
            }
        }

        Map<String, TableProfile> profiles = new LinkedHashMap<>();
        for (var table : snapshot.tables()) {
            if (table.name() == null || table.name().isBlank()) {
                continue;
            }
            String key = norm(table.name());
            List<String> temporal = new ArrayList<>();
            List<String> numeric = new ArrayList<>();
            List<String> categorical = new ArrayList<>();

            if (table.columns() != null) {
                for (var col : table.columns()) {
                    if (col.name() == null) continue;
                    String type = col.jdbcType() == null ? "" : col.jdbcType().toUpperCase(Locale.ROOT);
                    if (isTemporalType(type)) {
                        temporal.add(col.name());
                    } else if (isNumericType(type)) {
                        numeric.add(col.name());
                    } else {
                        categorical.add(col.name());
                    }
                }
            }

            int outCount = outgoing.getOrDefault(key, 0);
            int inCount = incoming.getOrDefault(key, 0);
            TableRole role = classifyRole(outCount, inCount, numeric.size(), categorical.size());

            profiles.put(key, new TableProfile(
                    table.schema(), table.name(), role, outCount, inCount,
                    List.copyOf(temporal), List.copyOf(numeric), List.copyOf(categorical)
            ));
        }

        return new SchemaGraph(snapshot.fingerprint(), Map.copyOf(profiles), Map.copyOf(adjacency));
    }

    private TableRole classifyRole(int outCount, int inCount, int numericCols, int catCols) {
        if (outCount >= 2 && numericCols == 0 && catCols <= 2) {
            return TableRole.BRIDGE_CANDIDATE;
        }
        if (outCount > inCount && numericCols >= 1) {
            return TableRole.FACT_CANDIDATE;
        }
        if (inCount >= 1 && catCols >= 1) {
            return TableRole.DIMENSION_CANDIDATE;
        }
        if (outCount >= 1 && numericCols >= 1) {
            return TableRole.FACT_CANDIDATE;
        }
        return TableRole.STANDALONE;
    }

    private boolean isTemporalType(String jdbcType) {
        return jdbcType.contains("DATE") || jdbcType.contains("TIME") || jdbcType.contains("TIMESTAMP");
    }

    private boolean isNumericType(String jdbcType) {
        return jdbcType.contains("INT") || jdbcType.contains("DECIMAL") || jdbcType.contains("NUMERIC")
                || jdbcType.contains("DOUBLE") || jdbcType.contains("FLOAT") || jdbcType.contains("REAL")
                || jdbcType.contains("BIGINT") || jdbcType.contains("SMALLINT") || jdbcType.contains("NUMBER");
    }

    private static String norm(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
