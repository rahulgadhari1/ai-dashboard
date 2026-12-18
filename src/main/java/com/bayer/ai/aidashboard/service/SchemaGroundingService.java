package com.bayer.ai.aidashboard.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

/** Supplies a bounded, verified physical-object inventory for SQL prompts. */
@Service
@RequiredArgsConstructor
public class SchemaGroundingService {
    private final SchemaMetadataService metadata;

    public String verifiedSchema() {
        StringBuilder out = new StringBuilder("AUTHORITATIVE PHYSICAL SCHEMA\n");
        for (String table : new TreeSet<>(metadata.getTables())) {
            out.append("TABLE ").append(table).append("\n");
            for (String column : new TreeSet<>(metadata.getColumnsForTable(table)))
                out.append("  ").append(table).append('.').append(column).append('\n');
        }
        out.append("A business dimension is not necessarily a separate table. ")
                .append("Use only the listed tables and their owned columns.\n");
        return out.toString();
    }

    public List<String> candidateOwners(String concept) {
        if (concept == null || concept.isBlank()) return List.of();
        Set<String> tokens = tokenize(concept);
        List<String> matches = new ArrayList<>();
        for (String table : new TreeSet<>(metadata.getTables()))
            for (String column : new TreeSet<>(metadata.getColumnsForTable(table)))
                if (!tokens.isEmpty() && tokenize(column).containsAll(tokens))
                    matches.add(table + "." + column);
        return List.copyOf(matches);
    }
    private Set<String> tokenize(String s) {
        Set<String> result = new HashSet<>();
        for (String t : s.toLowerCase(Locale.ROOT).split("[^a-z0-9]+"))
            if (t.length() > 2) result.add(t);
        return result;
    }
}
