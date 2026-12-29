package com.bayer.ai.aidashboard.adaptive;

import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Generic, schema-graph-driven deterministic multi-fact CTE skeleton builder.
 * Builds pre-aggregated CTEs strictly from bound measure tables and attaches
 * verified FK dimension joins so grouping attributes remain in scope.
 * For contribution/share queries with filters, keeps dimension filters in the
 * final outer SELECT so window denominators span all categories.
 */
@Component
@Slf4j
public class MultiFactCteSkeletonBuilder {

    public record SkeletonPlan(
            boolean multiFact,
            List<String> factTables,
            List<String> dimensionTables,
            List<String> verifiedEdges,
            String sqlSkeleton
    ) {
        public boolean hasSkeleton() {
            return sqlSkeleton != null && !sqlSkeleton.isBlank();
        }
    }

    public SkeletonPlan build(
            SchemaSnapshot snapshot,
            @Nullable SchemaGraphService.SchemaGraph graph,
            ResolvedAnalyticalRequest resolved,
            AnalyticalTemporalContract temporalContract,
            CompiledExpressionPlan expressions
    ) {
        if (snapshot == null || resolved == null) {
            return new SkeletonPlan(false, List.of(), List.of(), List.of(), "");
        }

        Map<String, SchemaSnapshot.TableInfo> tableByLower = indexTables(snapshot);
        Map<String, List<ResolvedAnalyticalRequest.Binding>> measuresByTable = groupBindingsByTable(resolved.measures());
        Map<String, List<ResolvedAnalyticalRequest.Binding>> dimsByTable = groupBindingsByTable(resolved.dimensions());

        Set<String> factTables = new LinkedHashSet<>(measuresByTable.keySet());
        if (graph != null && graph.profiles() != null) {
            for (String table : new ArrayList<>(factTables)) {
                SchemaGraphService.TableProfile profile = graph.profiles().get(table);
                if (profile != null
                        && profile.role() == SchemaGraphService.TableRole.BRIDGE_CANDIDATE
                        && measuresByTable.getOrDefault(table, List.of()).isEmpty()) {
                    factTables.remove(table);
                }
            }
        }

        Set<String> dimTables = new LinkedHashSet<>(dimsByTable.keySet());
        dimTables.removeAll(factTables);

        Set<String> allSeeds = new LinkedHashSet<>();
        allSeeds.addAll(factTables);
        allSeeds.addAll(dimTables);

        List<String> verifiedEdges = collectVerifiedEdges(snapshot, graph, allSeeds);
        boolean isMultiFact = factTables.size() > 1;

        if (factTables.isEmpty()) {
            log.debug("No bound fact tables for skeleton. connection={}", resolved.connectionId());
            return new SkeletonPlan(false, List.of(), List.copyOf(dimTables), verifiedEdges, "");
        }

        String dateTruncGranularity = resolveDateTruncGranularity(resolved, temporalContract);
        Map<String, Set<String>> fkColsByTable = collectFkColumnsByTable(snapshot);

        List<String> ctes = new ArrayList<>();
        List<String> cteAliases = new ArrayList<>();
        Map<String, Set<String>> cteProjectedCols = new LinkedHashMap<>();

        int idx = 0;
        for (String factTable : factTables) {
            idx++;
            String cteName = "fact_" + idx + "_" + sanitizeAlias(factTable) + "_agg";
            cteAliases.add(cteName);

            SchemaSnapshot.TableInfo tableInfo = tableByLower.get(factTable);
            Set<String> availableCols = extractColumnNames(tableInfo);
            Set<String> joinKeys = new LinkedHashSet<>(fkColsByTable.getOrDefault(factTable, Set.of()));
            joinKeys.retainAll(availableCols);

            List<String> selectExprs = new ArrayList<>();
            List<String> groupByExprs = new ArrayList<>();
            Set<String> projected = new LinkedHashSet<>();

            for (String keyCol : joinKeys) {
                selectExprs.add("t." + keyCol);
                groupByExprs.add("t." + keyCol);
                projected.add(keyCol);
            }

            if (dateTruncGranularity != null) {
                String dateCol = findTemporalColumn(tableInfo, dimsByTable.get(factTable));
                if (dateCol != null) {
                    String bucketExpr = "DATE_TRUNC('" + dateTruncGranularity + "', t." + dateCol + ")";
                    selectExprs.add(bucketExpr + " AS time_bucket");
                    groupByExprs.add(bucketExpr);
                    projected.add("time_bucket");
                }
            }

            for (ResolvedAnalyticalRequest.Binding measure : measuresByTable.getOrDefault(factTable, List.of())) {
                if (measure.column() == null || !availableCols.contains(measure.column().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                String colLower = measure.column().toLowerCase(Locale.ROOT);
                String aggExpr = formatAggregate(measure.aggregation(), "t." + colLower);
                String alias = sanitizeAlias(
                        measure.businessTerm() != null && !measure.businessTerm().isBlank()
                                ? measure.businessTerm()
                                : colLower
                );
                if (projected.add(alias)) {
                    selectExprs.add(aggExpr + " AS " + alias);
                }
            }

            if (selectExprs.isEmpty()) {
                selectExprs.add("COUNT(*) AS row_count");
                projected.add("row_count");
            }

            String qualifiedTable = qualifyTable(tableInfo, factTable);
            StringBuilder cte = new StringBuilder();
            cte.append(cteName).append(" AS (\n")
                    .append("  SELECT ").append(String.join(", ", selectExprs)).append("\n")
                    .append("  FROM ").append(qualifiedTable).append(" t");
            if (!groupByExprs.isEmpty()) {
                cte.append("\n  GROUP BY ").append(String.join(", ", groupByExprs));
            }
            cte.append("\n)");
            ctes.add(cte.toString());
            cteProjectedCols.put(cteName, projected);
        }

        String anchorCte = cteAliases.get(0);
        String anchorFactTable = factTables.iterator().next();
        List<String> outerSelect = new ArrayList<>();
        List<String> joins = new ArrayList<>();
        List<String> dimAliases = new ArrayList<>();
        String primaryMetricAlias = null;

        List<String> dimJoinClauses = buildDimensionJoins(snapshot, anchorCte, anchorFactTable, dimTables, tableByLower);
        for (String dimTable : dimTables) {
            SchemaSnapshot.TableInfo dimInfo = tableByLower.get(dimTable);
            String dimAlias = "d_" + sanitizeAlias(dimTable);
            for (ResolvedAnalyticalRequest.Binding dim : dimsByTable.getOrDefault(dimTable, List.of())) {
                if (dim.column() != null && !dim.column().isBlank()) {
                    String colLower = dim.column().toLowerCase(Locale.ROOT);
                    if (extractColumnNames(dimInfo).contains(colLower)) {
                        String alias = sanitizeAlias(dim.businessTerm());
                        outerSelect.add(dimAlias + "." + colLower + " AS " + alias);
                        dimAliases.add(alias);
                    }
                }
            }
        }

        for (String col : cteProjectedCols.getOrDefault(anchorCte, Set.of())) {
            outerSelect.add(anchorCte + "." + col);
            if (!col.endsWith("_id") && !"time_bucket".equals(col) && primaryMetricAlias == null) {
                primaryMetricAlias = col;
            }
        }

        for (int i = 1; i < cteAliases.size(); i++) {
            String rightCte = cteAliases.get(i);
            Set<String> sharedKeys = intersect(
                    cteProjectedCols.getOrDefault(anchorCte, Set.of()),
                    cteProjectedCols.getOrDefault(rightCte, Set.of())
            );
            if (!sharedKeys.isEmpty()) {
                List<String> onClauses = sharedKeys.stream()
                        .map(k -> anchorCte + "." + k + " = " + rightCte + "." + k)
                        .toList();
                joins.add("FULL OUTER JOIN " + rightCte + " ON " + String.join(" AND ", onClauses));
            }
            for (String col : cteProjectedCols.getOrDefault(rightCte, Set.of())) {
                if (!sharedKeys.contains(col)) {
                    outerSelect.add(rightCte + "." + col);
                    if (!col.endsWith("_id") && !"time_bucket".equals(col) && primaryMetricAlias == null) {
                        primaryMetricAlias = col;
                    }
                }
            }
        }

        StringBuilder sql = new StringBuilder();
        sql.append("WITH ").append(String.join(",\n", ctes)).append("\n");

        boolean isContribution = isContributionRequest(expressions);
        boolean hasRanking = resolved.rankings() != null && !resolved.rankings().isEmpty();

        if (isContribution && !dimAliases.isEmpty() && primaryMetricAlias != null) {
            String groupDim = dimAliases.get(0);
            String outerWhere = buildOuterFilterClause(resolved, dimAliases);

            sql.append(", base_agg AS (\n")
                    .append("  SELECT ").append(String.join(", ", outerSelect)).append("\n")
                    .append("  FROM ").append(anchorCte);
            if (!dimJoinClauses.isEmpty()) {
                sql.append("\n  ").append(String.join("\n  ", dimJoinClauses));
            }
            if (!joins.isEmpty()) {
                sql.append("\n  ").append(String.join("\n  ", joins));
            }
            sql.append("\n),\n")
                    .append("grouped_totals AS (\n")
                    .append("  SELECT ").append(groupDim).append(", SUM(").append(primaryMetricAlias).append(") AS metric_total\n")
                    .append("  FROM base_agg\n")
                    .append("  GROUP BY ").append(groupDim).append("\n")
                    .append("),\n")
                    .append("shares AS (\n")
                    .append("  SELECT ").append(groupDim).append(", metric_total,\n")
                    .append("         100.0 * metric_total / NULLIF(SUM(metric_total) OVER (), 0) AS contribution_pct\n")
                    .append("  FROM grouped_totals\n")
                    .append(")\n")
                    .append("SELECT * FROM shares");
            if (!outerWhere.isBlank()) {
                sql.append(" WHERE ").append(outerWhere);
            }
            sql.append(" ORDER BY contribution_pct DESC");
        } else if (hasRanking) {
            var ranking = resolved.rankings().get(0);
            String dir = "ASC".equalsIgnoreCase(ranking.direction()) ? "ASC" : "DESC";
            String orderTarget = outerSelect.stream()
                    .filter(s -> s.contains(" AS ") || s.contains("."))
                    .reduce((first, second) -> second)
                    .orElse("1");
            String metricRef = orderTarget.contains(" AS ")
                    ? orderTarget.substring(orderTarget.indexOf(" AS ") + 4).trim()
                    : orderTarget;
            sql.append(", ranked_result AS (\n")
                    .append("  SELECT ").append(String.join(", ", outerSelect)).append(",\n")
                    .append("         DENSE_RANK() OVER (ORDER BY ").append(metricRef).append(" ").append(dir).append(") AS rnk\n")
                    .append("  FROM ").append(anchorCte);
            if (!dimJoinClauses.isEmpty()) {
                sql.append("\n  ").append(String.join("\n  ", dimJoinClauses));
            }
            if (!joins.isEmpty()) {
                sql.append("\n  ").append(String.join("\n  ", joins));
            }
            sql.append("\n)\nSELECT * FROM ranked_result");
            if (ranking.topN() != null && ranking.topN() > 0) {
                sql.append(" WHERE rnk <= ").append(ranking.topN());
            }
            sql.append(" ORDER BY rnk");
        } else {
            sql.append("SELECT ").append(String.join(", ", outerSelect)).append("\n")
                    .append("FROM ").append(anchorCte);
            if (!dimJoinClauses.isEmpty()) {
                sql.append("\n").append(String.join("\n", dimJoinClauses));
            }
            if (!joins.isEmpty()) {
                sql.append("\n").append(String.join("\n", joins));
            }
        }

        if (expressions != null && !expressions.sqlByTerm().isEmpty()) {
            log.debug("Compiled expressions available for outer projection: {}", expressions.sqlByTerm().keySet());
        }

        log.info(
                "Built deterministic CTE skeleton. connection={}, multiFact={}, contribution={}, factTables={}, dimTables={}, ctes={}, verifiedEdges={}",
                resolved.connectionId(), isMultiFact, isContribution, factTables, dimTables, cteAliases.size(), verifiedEdges.size()
        );

        return new SkeletonPlan(
                isMultiFact,
                List.copyOf(factTables),
                List.copyOf(dimTables),
                verifiedEdges,
                sql.toString()
        );
    }

    private boolean isContributionRequest(@Nullable CompiledExpressionPlan expressions) {
        if (expressions != null && expressions.sqlByTerm() != null) {
            for (String key : expressions.sqlByTerm().keySet()) {
                String lower = key == null ? "" : key.toLowerCase(Locale.ROOT);
                if (lower.contains("contribution") || lower.contains("share") || lower.contains("pct") || lower.contains("percent")) {
                    return true;
                }
            }
        }
        return false;
    }

    private String buildOuterFilterClause(
            ResolvedAnalyticalRequest resolved,
            List<String> dimAliases
    ) {
        if (resolved.filters() == null || resolved.filters().isEmpty() || dimAliases.isEmpty()) {
            return "";
        }
        List<String> predicates = new ArrayList<>();
        for (var f : resolved.filters()) {
            if (f == null || f.dimensionTerm() == null) {
                continue;
            }
            String alias = sanitizeAlias(f.dimensionTerm());
            if (!dimAliases.contains(alias)) {
                continue;
            }
            String rawValue = extractFirstFilterValue(f);
            if (rawValue == null || rawValue.isBlank()) {
                continue;
            }
            String val = rawValue.replace("'", "''");
            predicates.add(alias + " ILIKE '" + val + "'");
        }
        return String.join(" AND ", predicates);
    }

    @Nullable
    private String extractFirstFilterValue(Object filter) {
        for (String methodName : List.of("values", "value", "literal", "filterValue", "operand", "rawValue")) {
            try {
                Method m = filter.getClass().getMethod(methodName);
                Object result = m.invoke(filter);
                if (result instanceof Collection<?> col && !col.isEmpty()) {
                    Object first = col.iterator().next();
                    return first == null ? null : String.valueOf(first).trim();
                }
                if (result != null) {
                    return String.valueOf(result).trim();
                }
            } catch (ReflectiveOperationException ignored) {
                // Try next accessor name
            }
        }
        return null;
    }

    private List<String> buildDimensionJoins(
            SchemaSnapshot snapshot,
            String anchorCte,
            String anchorFactTable,
            Set<String> dimTables,
            Map<String, SchemaSnapshot.TableInfo> tableByLower
    ) {
        List<String> clauses = new ArrayList<>();
        if (snapshot.foreignKeys() == null || dimTables.isEmpty()) {
            return clauses;
        }
        for (String dimTable : dimTables) {
            SchemaSnapshot.ForeignKeyInfo matchingFk = snapshot.foreignKeys().stream()
                    .filter(fk -> fk.sourceTable() != null && fk.targetTable() != null
                            && fk.sourceTable().equalsIgnoreCase(anchorFactTable)
                            && fk.targetTable().equalsIgnoreCase(dimTable))
                    .findFirst()
                    .orElse(null);
            if (matchingFk == null) {
                continue;
            }
            SchemaSnapshot.TableInfo dimInfo = tableByLower.get(dimTable);
            String qualifiedDim = qualifyTable(dimInfo, dimTable);
            String dimAlias = "d_" + sanitizeAlias(dimTable);
            clauses.add("LEFT JOIN " + qualifiedDim + " " + dimAlias
                    + " ON " + anchorCte + "." + matchingFk.sourceColumn().toLowerCase(Locale.ROOT)
                    + " = " + dimAlias + "." + matchingFk.targetColumn().toLowerCase(Locale.ROOT));
        }
        return clauses;
    }

    private String formatAggregate(@Nullable String agg, String qualifiedCol) {
        if (agg == null || agg.isBlank()) {
            return "SUM(" + qualifiedCol + ")";
        }
        return switch (agg.trim().toUpperCase(Locale.ROOT)) {
            case "AVG" -> "AVG(" + qualifiedCol + ")";
            case "MIN" -> "MIN(" + qualifiedCol + ")";
            case "MAX" -> "MAX(" + qualifiedCol + ")";
            case "COUNT" -> "COUNT(" + qualifiedCol + ")";
            case "COUNT_DISTINCT" -> "COUNT(DISTINCT " + qualifiedCol + ")";
            default -> "SUM(" + qualifiedCol + ")";
        };
    }

    private Map<String, SchemaSnapshot.TableInfo> indexTables(SchemaSnapshot snapshot) {
        Map<String, SchemaSnapshot.TableInfo> map = new LinkedHashMap<>();
        if (snapshot.tables() != null) {
            for (var t : snapshot.tables()) {
                if (t.name() != null) {
                    map.putIfAbsent(t.name().toLowerCase(Locale.ROOT), t);
                }
            }
        }
        return map;
    }

    private Map<String, List<ResolvedAnalyticalRequest.Binding>> groupBindingsByTable(
            List<ResolvedAnalyticalRequest.Binding> bindings
    ) {
        Map<String, List<ResolvedAnalyticalRequest.Binding>> map = new LinkedHashMap<>();
        if (bindings != null) {
            for (var b : bindings) {
                if (b.table() != null && !b.table().isBlank()) {
                    map.computeIfAbsent(b.table().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(b);
                }
            }
        }
        return map;
    }

    private List<String> collectVerifiedEdges(
            SchemaSnapshot snapshot,
            @Nullable SchemaGraphService.SchemaGraph graph,
            Set<String> seeds
    ) {
        Set<String> edges = new LinkedHashSet<>();
        if (snapshot.foreignKeys() != null) {
            for (var fk : snapshot.foreignKeys()) {
                if (fk.sourceTable() == null || fk.targetTable() == null) continue;
                String s = fk.sourceTable().toLowerCase(Locale.ROOT);
                String t = fk.targetTable().toLowerCase(Locale.ROOT);
                if (seeds.contains(s) || seeds.contains(t)) {
                    edges.add(s + "." + fk.sourceColumn().toLowerCase(Locale.ROOT)
                            + " = " + t + "." + fk.targetColumn().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (graph != null && !graph.adjacency().isEmpty()) {
            List<String> seedList = new ArrayList<>(seeds);
            for (int i = 0; i < seedList.size(); i++) {
                for (int j = i + 1; j < seedList.size(); j++) {
                    for (var edge : graph.shortestPath(seedList.get(i), seedList.get(j))) {
                        edges.add(edge.fromTable().toLowerCase(Locale.ROOT) + "." + edge.fromColumn().toLowerCase(Locale.ROOT)
                                + " = " + edge.toTable().toLowerCase(Locale.ROOT) + "." + edge.toColumn().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return List.copyOf(edges);
    }

    private Map<String, Set<String>> collectFkColumnsByTable(SchemaSnapshot snapshot) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        if (snapshot.foreignKeys() != null) {
            for (var fk : snapshot.foreignKeys()) {
                if (fk.sourceTable() != null && fk.sourceColumn() != null) {
                    map.computeIfAbsent(fk.sourceTable().toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>())
                            .add(fk.sourceColumn().toLowerCase(Locale.ROOT));
                }
            }
        }
        return map;
    }

    private Set<String> extractColumnNames(@Nullable SchemaSnapshot.TableInfo table) {
        Set<String> cols = new LinkedHashSet<>();
        if (table != null && table.columns() != null) {
            for (var c : table.columns()) {
                if (c.name() != null) cols.add(c.name().toLowerCase(Locale.ROOT));
            }
        }
        return cols;
    }

    @Nullable
    private String findTemporalColumn(
            @Nullable SchemaSnapshot.TableInfo table,
            @Nullable List<ResolvedAnalyticalRequest.Binding> dims
    ) {
        if (dims != null) {
            for (var d : dims) {
                String jdbc = d.jdbcType() == null ? "" : d.jdbcType().toUpperCase(Locale.ROOT);
                String col = d.column() == null ? "" : d.column().toLowerCase(Locale.ROOT);
                if (jdbc.contains("DATE") || jdbc.contains("TIME") || col.contains("date") || col.endsWith("_at")) {
                    return col;
                }
            }
        }
        if (table != null && table.columns() != null) {
            for (var c : table.columns()) {
                String jdbc = c.jdbcType() == null ? "" : c.jdbcType().toUpperCase(Locale.ROOT);
                if (jdbc.contains("DATE") || jdbc.contains("TIME") || jdbc.contains("TIMESTAMP")) {
                    return c.name().toLowerCase(Locale.ROOT);
                }
            }
        }
        return null;
    }

    @Nullable
    private String resolveDateTruncGranularity(
            ResolvedAnalyticalRequest resolved,
            AnalyticalTemporalContract temporalContract
    ) {
        if (temporalContract == null || !temporalContract.requiresTimeBucketing()) {
            return null;
        }
        if (resolved.timeRequirements() != null) {
            for (var t : resolved.timeRequirements()) {
                if (t.granularity() != null && !"NONE".equalsIgnoreCase(t.granularity())) {
                    return t.granularity().toLowerCase(Locale.ROOT);
                }
            }
        }
        for (var b : temporalContract.timeBuckets()) {
            if (!"NONE".equalsIgnoreCase(b.granularity())) {
                return b.granularity().toLowerCase(Locale.ROOT);
            }
        }
        return "month";
    }

    private String qualifyTable(@Nullable SchemaSnapshot.TableInfo info, String fallback) {
        if (info == null) return fallback;
        if (info.schema() != null && !info.schema().isBlank()) {
            return info.schema().toLowerCase(Locale.ROOT) + "." + info.name().toLowerCase(Locale.ROOT);
        }
        return info.name().toLowerCase(Locale.ROOT);
    }

    private String sanitizeAlias(String raw) {
        if (raw == null || raw.isBlank()) return "col";
        String cleaned = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_").replaceAll("^_+|_+$", "");
        return cleaned.isEmpty() ? "col" : cleaned;
    }

    private Set<String> intersect(Set<String> a, Set<String> b) {
        Set<String> out = new LinkedHashSet<>(a);
        out.retainAll(b);
        return out;
    }
}