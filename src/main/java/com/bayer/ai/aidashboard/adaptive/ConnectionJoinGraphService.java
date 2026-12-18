package com.bayer.ai.aidashboard.adaptive;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ConnectionJoinGraphService {
    private final ConnectionSchemaMetadataService metadata;
    public List<SchemaSnapshot.ForeignKeyInfo> direct(String connectionId, String schemaA, String tableA, String schemaB, String tableB) {
        return metadata.snapshot(connectionId).foreignKeys().stream().filter(k ->
            (Objects.equals(k.sourceSchema(), schemaA) && Objects.equals(k.sourceTable(), tableA) &&
             Objects.equals(k.targetSchema(), schemaB) && Objects.equals(k.targetTable(), tableB)) ||
            (Objects.equals(k.sourceSchema(), schemaB) && Objects.equals(k.sourceTable(), tableB) &&
             Objects.equals(k.targetSchema(), schemaA) && Objects.equals(k.targetTable(), tableA))).toList();
    }
    public List<SchemaSnapshot.ForeignKeyInfo> shortestPath(String connectionId, String schemaA, String tableA, String schemaB, String tableB) {
        record Node(String schema, String table) {}
        Node start = new Node(schemaA, tableA), end = new Node(schemaB, tableB);
        if (start.equals(end)) return List.of();
        Map<Node, List<SchemaSnapshot.ForeignKeyInfo>> edges = new HashMap<>();
        for (var fk : metadata.snapshot(connectionId).foreignKeys()) {
            edges.computeIfAbsent(new Node(fk.sourceSchema(), fk.sourceTable()), ignored -> new ArrayList<>()).add(fk);
            edges.computeIfAbsent(new Node(fk.targetSchema(), fk.targetTable()), ignored -> new ArrayList<>()).add(fk);
        }
        Queue<Node> queue = new ArrayDeque<>(); queue.add(start);
        Map<Node, Node> previous = new HashMap<>();
        Map<Node, SchemaSnapshot.ForeignKeyInfo> via = new HashMap<>();
        previous.put(start, null);
        while (!queue.isEmpty()) {
            Node current = queue.remove();
            for (var fk : edges.getOrDefault(current, List.of())) {
                Node src = new Node(fk.sourceSchema(), fk.sourceTable());
                Node next = current.equals(src) ? new Node(fk.targetSchema(), fk.targetTable()) : src;
                if (previous.containsKey(next)) continue;
                previous.put(next, current); via.put(next, fk);
                if (next.equals(end)) {
                    List<SchemaSnapshot.ForeignKeyInfo> path = new ArrayList<>();
                    for (Node n = end; !n.equals(start); n = previous.get(n)) path.add(via.get(n));
                    Collections.reverse(path); return List.copyOf(path);
                }
                queue.add(next);
            }
        }
        return List.of(); // Empty also means same table; caller should distinguish using endpoints.
    }
}
