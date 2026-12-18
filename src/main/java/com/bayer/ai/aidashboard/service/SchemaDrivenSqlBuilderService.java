package com.bayer.ai.aidashboard.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.util.*;
import java.util.regex.*;

/**
 * Conservative, schema-independent SQL builder for a subset of analytical requests.
 * It never guesses join keys or physical column names. Ambiguous requests return empty,
 * so the existing LLM pipeline can handle them.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SchemaDrivenSqlBuilderService {
    private final JdbcTemplate jdbc;

    public Optional < String > tryBuild(String question) {
        if (question == null || question.isBlank()) return Optional.empty();
        try {
            Catalog catalog = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback < Catalog > ) this::readCatalog);
            if (catalog == null) return Optional.empty();
            Request request = resolve(question, catalog);
            if (request == null) return Optional.empty();
            String sql = render(request);
            log.info("Metadata-driven SQL constructed for {} source(s)", request.sources.size());
            return Optional.of(sql);
        } catch (Exception ex) {
            log.info("Metadata-driven construction not applicable: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private Catalog readCatalog(Connection connection) throws SQLException {
        DatabaseMetaData md = connection.getMetaData();
        Catalog catalog = new Catalog();
        String schema = connection.getSchema();
        try (ResultSet tables = md.getTables(connection.getCatalog(), schema, "%", new String[] {
                "TABLE",
                "VIEW"
        })) {
            while (tables.next()) {
                String name = tables.getString("TABLE_NAME");
                String namespace = tables.getString("TABLE_SCHEM");
                if (!safe(name) || (namespace != null && !safe(namespace))) continue;
                Source source = new Source(namespace, name);
                try (ResultSet cols = md.getColumns(connection.getCatalog(), namespace, name, "%")) {
                    while (cols.next()) {
                        String col = cols.getString("COLUMN_NAME");
                        if (safe(col)) source.columns.put(col.toLowerCase(Locale.ROOT),
                                new Col(col, cols.getInt("DATA_TYPE")));
                    }
                }
                try (ResultSet keys = md.getPrimaryKeys(connection.getCatalog(), namespace, name)) {
                    while (keys.next()) source.primaryKeys.add(keys.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
                catalog.sources.put(name.toLowerCase(Locale.ROOT), source);
            }
        }
        for (Source source: catalog.sources.values()) {
            try (ResultSet keys = md.getImportedKeys(connection.getCatalog(), source.schema, source.name)) {
                while (keys.next()) {
                    String other = keys.getString("PKTABLE_NAME");
                    if (catalog.sources.containsKey(other.toLowerCase(Locale.ROOT)))
                        catalog.links.add(new Link(source.name, keys.getString("FKCOLUMN_NAME"),
                                other, keys.getString("PKCOLUMN_NAME")));
                }
            }
        }
        return catalog;
    }

    private Request resolve(String question, Catalog catalog) {
        String q = normalized(question);
        boolean trend = any(q, "trend", "monthly", "daily", "weekly", "quarterly", "yearly", "over time");
        boolean rank = any(q, "rank", "ranking", "highest", "top ", "best selling", "best-selling");
        boolean complex = any(q, "quartile", "percentile", "outpaced", "halo effect", "cohort",
                "median", "anomal", "risk score", "forecast", "attribution", "before reorder");
        if (complex || rank) return null; // Do not silently substitute ORDER BY for actual ranking.
        int limit = explicitTop(q);
        List < Source > sources = new ArrayList < > (catalog.sources.values());
        // Only include a source when its table name or distinctive column names
        // match user terminology. No table-specific names are embedded here.
        sources.sort(Comparator.comparingInt((Source s) -> -matchScore(q, s)));
        List < Source > candidates = sources.stream().filter(s -> matchScore(q, s) > 0).limit(5).toList();
        if (candidates.isEmpty()) return null;

        Source fact = null;
        Col measure = null;
        int measureScore = 0;
        for (Source source: candidates) {
            for (Col col: source.columns.values()) {
                if (!numeric(col.type) || source.primaryKeys.contains(col.name.toLowerCase(Locale.ROOT))) continue;
                int score = fieldScore(q, col.name);
                if (score > measureScore) {
                    fact = source;
                    measure = col;
                    measureScore = score;
                }
            }
        }
        boolean count = any(q, "how many", "count ", "number of") && measureScore == 0;
        if (fact == null) {
            if (!count) return null;
            fact = candidates.get(0);
        }
        if (!count && measureScore < 2) return null;
        if (any(q, "average", "avg ", "last ", "past ", "within ", "before ", "after ",
                "between ", "below ", "above ", "zero ", "expir", "reorder", "stock on hand",
                "click through", "conversion rate", "return on", "unique", "distinct", "list all")) return null;
        // This fast path only handles simple one-measure sums/counts. Compound
        // measures, conditional predicates and relative time filters require a plan.
        if (any(q, " and ", " versus ", " vs ", " against ", "compared to")) return null;

        Col time = null;
        if (trend) {
            for (Col c: fact.columns.values())
                if (date(c.type) && fieldScore(q, c.name) >= 0) {
                    time = c;
                    break;
                }
            if (time == null) return null;
        }
        List < Dimension > dimensions = new ArrayList < > ();
        for (Source source: candidates) {
            for (Col col: source.columns.values()) {
                if (numeric(col.type) || date(col.type) || source.primaryKeys.contains(col.name.toLowerCase(Locale.ROOT))) continue;
                if (fieldScore(q, col.name) < 2) continue;
                if (source == fact) dimensions.add(new Dimension(source, col, null));
                else {
                    Link link = directLink(catalog, fact, source);
                    if (link != null) dimensions.add(new Dimension(source, col, link));
                }
            }
        }
        dimensions.sort(Comparator.comparingInt((Dimension d) -> -fieldScore(q, d.column.name)));
        // Avoid ambiguous dimensions, multi-hop joins and many-to-many measures.
        if (dimensions.size() > 2) dimensions = new ArrayList < > (dimensions.subList(0, 2));
        if (!trend && dimensions.isEmpty() && any(q, " by ", " each ", " per ", "across ")) return null;
        for (Dimension d: dimensions) {
            if (d.link != null && d.link.pkTable.equalsIgnoreCase(fact.name)) return null;
        }
        // Avoid accidental many-to-many joins and multiple dimensions from the same source.
        if (dimensions.stream().filter(d -> d.link != null).count() > 1) return null;
        if (rank && dimensions.isEmpty()) return null;
        if (rank && limit == 0 && !q.contains("all")) return null;
        String grain = q.contains("daily") ? "day" : q.contains("weekly") ? "week" :
                q.contains("quarterly") ? "quarter" : q.contains("yearly") ? "year" : "month";
        return new Request(fact, measure, count, trend, time, dimensions, rank, limit,
                List.of(fact), grain);
    }

    private String render(Request r) {
        StringBuilder sql = new StringBuilder("SELECT ");
        List < String > groups = new ArrayList < > ();
        if (r.trend) {
            String period = r.grain;
            String time = "DATE_TRUNC('" + period + "', f." + ident(r.time.name) + ")";
            sql.append(time).append(" AS period, ");
            groups.add(time);
        }
        Map < String, Link > joins = new LinkedHashMap < > ();
        int i = 1;
        for (Dimension dimension: r.dimensions) {
            String alias = dimension.source == r.fact ? "f" : "d" + i++;
            String expr = alias + "." + ident(dimension.column.name);
            sql.append(expr).append(" AS ").append(ident(dimension.column.name)).append(", ");
            groups.add(expr);
            if (dimension.link != null) joins.put(alias, dimension.link);
        }
        String aggregate = r.count ? "COUNT(*)" : "SUM(f." + ident(r.measure.name) + ")";
        sql.append(aggregate).append(" AS metric_value FROM ").append(qualified(r.fact)).append(" f");
        for (Map.Entry < String, Link > entry: joins.entrySet()) {
            Link link = entry.getValue();
            Source other = r.dimensions.stream().filter(d -> d.link == link).findFirst().orElseThrow().source;
            boolean factIsForeign = link.fkTable.equalsIgnoreCase(r.fact.name);
            String left = factIsForeign ? link.fkColumn : link.pkColumn;
            String right = factIsForeign ? link.pkColumn : link.fkColumn;
            sql.append(" JOIN ").append(qualified(other)).append(" ").append(entry.getKey())
                    .append(" ON f.").append(ident(left)).append(" = ").append(entry.getKey())
                    .append(".").append(ident(right));
        }
        if (!groups.isEmpty()) sql.append(" GROUP BY ").append(String.join(", ", groups));
        if (r.trend) sql.append(" ORDER BY period");
        else if (r.rank || r.limit > 0) sql.append(" ORDER BY metric_value DESC");
        if (r.limit > 0) sql.append(" LIMIT ").append(r.limit);
        return sql.toString();
    }

    private Link directLink(Catalog c, Source a, Source b) {
        List < Link > links = c.links.stream().filter(l ->
                (l.fkTable.equalsIgnoreCase(a.name) && l.pkTable.equalsIgnoreCase(b.name)) ||
                        (l.pkTable.equalsIgnoreCase(a.name) && l.fkTable.equalsIgnoreCase(b.name))).toList();
        return links.size() == 1 ? links.get(0) : null;
    }
    private int matchScore(String q, Source s) {
        int score = fieldScore(q, s.name);
        for (Col c: s.columns.values()) score = Math.max(score, fieldScore(q, c.name));
        return score;
    }
    private int fieldScore(String q, String field) {
        String[] words = field.toLowerCase(Locale.ROOT).split("[_\\W]+");
        int score = 0;
        for (String word: words) {
            if (word.length() < 3 || Set.of("total", "amount", "count", "name", "date", "number", "value", "type", "code").contains(word)) continue;
            if (Pattern.compile("\\b" + Pattern.quote(word) + "s?\\b").matcher(q).find()) score += 2;
        }
        return score;
    }
    private int explicitTop(String q) {
        Matcher m = Pattern.compile("\\btop\\s+(\\d{1,4})\\b").matcher(q);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }
    private String normalized(String q) {
        return q.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ");
    }
    private boolean any(String q, String...terms) {
        for (String t: terms)
            if (q.contains(t)) return true;
        return false;
    }
    private boolean numeric(int t) {
        return Set.of(Types.INTEGER, Types.BIGINT, Types.SMALLINT, Types.NUMERIC, Types.DECIMAL, Types.FLOAT, Types.DOUBLE, Types.REAL).contains(t);
    }
    private boolean date(int t) {
        return Set.of(Types.DATE, Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE).contains(t);
    }
    private boolean safe(String s) {
        return s != null && s.matches("[A-Za-z_][A-Za-z_0-9]*");
    }
    private String ident(String name) {
        if (!safe(name)) throw new IllegalArgumentException("Unsafe identifier");
        return "\"" + name + "\"";
    }
    private String qualified(Source s) {
        return s.schema == null ? ident(s.name) : ident(s.schema) + "." + ident(s.name);
    }

    private static final class Catalog {
        final Map < String, Source > sources = new LinkedHashMap < > ();
        final List < Link > links = new ArrayList < > ();
    }
    private static final class Source {
        final String schema, name;
        final Map < String, Col > columns = new LinkedHashMap < > ();
        final Set < String > primaryKeys = new HashSet < > ();
        Source(String schema, String name) {
            this.schema = schema;
            this.name = name;
        }
    }
    private record Col(String name, int type) {}
    private record Link(String fkTable, String fkColumn, String pkTable, String pkColumn) {}
    private record Dimension(Source source, Col column, Link link) {}
    private record Request(Source fact, Col measure, boolean count, boolean trend, Col time,
                           List < Dimension > dimensions, boolean rank, int limit, List < Source > sources,
                           String grain) {}
}