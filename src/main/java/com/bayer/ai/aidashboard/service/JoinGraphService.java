package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.ForeignKeyRelation;
import com.bayer.ai.aidashboard.model.JoinNode;
import com.bayer.ai.aidashboard.model.JoinPath;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

/** Join graph containing verified single-column foreign keys only. */
@Service
@RequiredArgsConstructor
@Slf4j
public class JoinGraphService {
    private final SchemaMetadataService schemaMetadataService;
    private final Map < String, List < ForeignKeyRelation >> graph = new HashMap < > ();
    private final List < ForeignKeyRelation > allRelations = new ArrayList < > ();

    @PostConstruct
    public void initialize() {
        rebuildGraph();
    }

    public synchronized void rebuildGraph() {
        graph.clear();
        allRelations.clear();
        Set < String > seen = new HashSet < > ();
        for (ForeignKeyRelation relation: schemaMetadataService.getRelationships()) {
            if (!schemaMetadataService.tableExists(relation.getSourceTable()) ||
                    !schemaMetadataService.tableExists(relation.getTargetTable()) ||
                    !schemaMetadataService.columnExists(relation.getSourceTable(), relation.getSourceColumn()) ||
                    !schemaMetadataService.columnExists(relation.getTargetTable(), relation.getTargetColumn())) continue;
            String key = norm(relation.getSourceTable()) + "." + norm(relation.getSourceColumn()) +
                    "->" + norm(relation.getTargetTable()) + "." + norm(relation.getTargetColumn());
            if (seen.add(key)) {
                allRelations.add(relation);
                graph.computeIfAbsent(norm(relation.getSourceTable()), k -> new ArrayList < > ()).add(relation);
                graph.computeIfAbsent(norm(relation.getTargetTable()), k -> new ArrayList < > ()).add(relation);
            }
        }
        log.info("Join graph initialized with {} tables and {} verified relations", graph.size(), allRelations.size());
    }

    public synchronized JoinPath findShortestPath(String sourceTable, String targetTable) {
        String source = norm(sourceTable), target = norm(targetTable);
        if (!schemaMetadataService.tableExists(source) || !schemaMetadataService.tableExists(target)) return null;
        if (source.equals(target)) return JoinPath.builder().relations(new ArrayList < > ()).build();
        Set < String > visited = new HashSet < > ();
        Deque < JoinNode > queue = new ArrayDeque < > ();
        queue.add(new JoinNode(source, null, null));
        visited.add(source);
        while (!queue.isEmpty()) {
            JoinNode current = queue.removeFirst();
            for (ForeignKeyRelation relation: graph.getOrDefault(current.getCurrentTable(), List.of())) {
                String next = other(current.getCurrentTable(), relation);
                if (next == null || !visited.add(next)) continue;
                JoinNode node = new JoinNode(next, relation, current);
                if (next.equals(target)) return buildPath(node);
                queue.addLast(node);
            }
        }
        return null;
    }

    private JoinPath buildPath(JoinNode node) {
        List < ForeignKeyRelation > relations = new ArrayList < > ();
        for (JoinNode current = node; current != null && current.getRelation() != null; current = current.getParent())
            relations.add(current.getRelation());
        Collections.reverse(relations);
        return JoinPath.builder().relations(relations).build();
    }

    private String other(String table, ForeignKeyRelation relation) {
        if (norm(relation.getSourceTable()).equals(table)) return norm(relation.getTargetTable());
        if (norm(relation.getTargetTable()).equals(table)) return norm(relation.getSourceTable());
        return null;
    }

    public synchronized boolean canJoinDirectly(String left, String right) {
        return getRelationsBetween(left, right).size() > 0;
    }

    /** Legacy API: means connected by a verified path, not necessarily directly joinable. */
    public boolean canJoin(String left, String right) {
        return pathExists(left, right);
    }

    public boolean pathExists(String source, String target) {
        return findShortestPath(source, target) != null;
    }

    public synchronized List < ForeignKeyRelation > getRelationsBetween(String left, String right) {
        String a = norm(left), b = norm(right);
        return graph.getOrDefault(a, List.of()).stream().filter(r ->
                (norm(r.getSourceTable()).equals(a) && norm(r.getTargetTable()).equals(b)) ||
                        (norm(r.getSourceTable()).equals(b) && norm(r.getTargetTable()).equals(a))).toList();
    }

    public synchronized List < String > getConnectedTables(String table) {
        String t = norm(table);
        return graph.getOrDefault(t, List.of()).stream()
                .map(r -> other(t, r)).filter(Objects::nonNull).distinct().sorted().toList();
    }

    public synchronized List < ForeignKeyRelation > getDirectRelations(String table) {
        return List.copyOf(graph.getOrDefault(norm(table), List.of()));
    }

    public synchronized String buildJoinGuidancePrompt() {
        StringBuilder sb = new StringBuilder("VERIFIED DIRECT JOIN RELATIONSHIPS\n");
        allRelations.stream().sorted(Comparator.comparing(ForeignKeyRelation::joinExpression))
                .forEach(r -> sb.append(r.joinExpression()).append('\n'));
        sb.append("A multi-hop path requires all intermediate joins. ")
                .append("Do not join nonadjacent tables directly based only on shared column names. ")
                .append("Do not join independent raw fact sources before aggregation.\n");
        return sb.toString();
    }

    /**
     * Connects required tables to the already connected set, adding the shortest
     * verified path each time. Returns null if any required table is unreachable.
     */
    public synchronized JoinPath discoverPathForTables(Set < String > requiredTables) {
        if (requiredTables == null || requiredTables.isEmpty())
            return JoinPath.builder().relations(new ArrayList < > ()).build();
        TreeSet < String > remaining = new TreeSet < > ();
        for (String table: requiredTables) {
            if (!schemaMetadataService.tableExists(table)) return null;
            remaining.add(norm(table));
        }
        String first = remaining.pollFirst();
        Set < String > connected = new HashSet < > ();
        connected.add(first);
        List < ForeignKeyRelation > result = new ArrayList < > ();
        Set < String > used = new HashSet < > ();
        while (!remaining.isEmpty()) {
            JoinPath best = null;
            String destination = null;
            for (String from: connected)
                for (String to: remaining) {
                    JoinPath path = findShortestPath(from, to);
                    if (path != null && (best == null || path.length() < best.length())) {
                        best = path;
                        destination = to;
                    }
                }
            if (best == null) return null;
            for (ForeignKeyRelation relation: best.getRelations()) {
                String key = norm(relation.getSourceTable()) + "." + norm(relation.getSourceColumn()) +
                        "->" + norm(relation.getTargetTable()) + "." + norm(relation.getTargetColumn());
                if (used.add(key)) result.add(relation);
                connected.add(norm(relation.getSourceTable()));
                connected.add(norm(relation.getTargetTable()));
            }
            connected.add(destination);
            remaining.removeAll(connected);
        }
        return JoinPath.builder().relations(result).build();
    }

    private String norm(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).trim();
    }
}