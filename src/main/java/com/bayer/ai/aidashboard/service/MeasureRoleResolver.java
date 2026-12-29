package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.DashboardDecision;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class MeasureRoleResolver {

    public enum MeasureKind {
        ADDITIVE_PRIMARY,
        ADDITIVE_VOLUME,
        RATIO_OR_RATE,
        CUSTOM
    }

    private static final Pattern NON_ADDITIVE_PATTERN = Pattern.compile(
            "(?i)(^|[_\\W])(rate|pct|percent|percentage|ratio|share|" +
                    "roi|roas|ctr|cvr|avg|average|mean|median|index|" +
                    "margin|yield|utilization|conversion|growth|retention|" +
                    "churn|score)([_\\W]|$)"
    );

    private static final Pattern VOLUME_PATTERN = Pattern.compile(
            "(?i)(^|[_\\W])(count|cnt|qty|quantity|units|volume|" +
                    "headcount|items|transactions|orders|visits|clicks|" +
                    "impressions)([_\\W]|$)"
    );

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile(
            "(?i)(^|[_\\W])(id|identifier|code|key|rank|rnk|" +
                    "seq|sequence|ordinal|rownum|row_number|" +
                    "year|month|day|quarter|week)([_\\W]|$)"
    );

    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(?i)(^|[_\\W])(date|month|period|quarter|week|" +
                    "year|day|time|timestamp|datetime)([_\\W]|$)"
    );

    private final Set<String> preferredTokens;
    private final Set<String> deprioritizedTokens;

    public MeasureRoleResolver(
            @Value("${dashboard.insights.preferred-measure-tokens:}")
            String preferredTokens,
            @Value("${dashboard.insights.deprioritized-measure-tokens:}")
            String deprioritizedTokens) {

        this.preferredTokens = parseTokens(preferredTokens);
        this.deprioritizedTokens = parseTokens(deprioritizedTokens);
    }

    public String resolvePrimaryMeasure(
            DashboardDecision decision,
            List<Map<String, Object>> rows) {

        Map<String, Object> first = firstNonNullRow(rows);

        if (first == null) {
            return null;
        }

        if (decision != null && decision.getYAxis() != null) {
            String selected = decision.getYAxis();

            if (first.containsKey(selected)
                    && hasNumericValues(rows, selected)) {
                return selected;
            }
        }

        return resolvePrimaryMeasure(rows);
    }

    public String resolvePrimaryMeasure(
            List<Map<String, Object>> rows) {

        return rankMeasures(rows).stream()
                .findFirst()
                .orElse(null);
    }

    public List<String> rankMeasures(
            List<Map<String, Object>> rows) {

        Map<String, Object> first = firstNonNullRow(rows);

        if (first == null) {
            return List.of();
        }

        return first.keySet().stream()
                .filter(Objects::nonNull)
                .filter(col -> !isIdentifier(col))
                .filter(col -> !isDateColumn(col))
                .filter(col -> hasNumericValues(rows, col))
                .sorted(
                        Comparator.comparingInt(this::structuralTier)
                                .thenComparing(
                                        (String a, String b) ->
                                                averageAbs(rows, b)
                                                        .compareTo(
                                                                averageAbs(rows, a)
                                                        )
                                )
                                .thenComparing(Comparator.naturalOrder())
                )
                .toList();
    }

    public List<String> findSecondaryMeasures(
            List<Map<String, Object>> rows,
            String primaryColumn) {

        return rankMeasures(rows).stream()
                .filter(col -> !Objects.equals(col, primaryColumn))
                .toList();
    }

    public String resolveDimensionColumn(
            DashboardDecision decision,
            List<Map<String, Object>> rows) {

        Map<String, Object> first = firstNonNullRow(rows);

        if (first == null) {
            return null;
        }

        if (decision != null && decision.getXAxis() != null) {
            String selected = decision.getXAxis();

            if (first.containsKey(selected)) {
                return selected;
            }
        }

        String dateColumn = resolveDateColumn(rows);

        if (dateColumn != null) {
            return dateColumn;
        }

        return first.keySet().stream()
                .filter(Objects::nonNull)
                .filter(col -> !hasNumericValues(rows, col))
                .findFirst()
                .orElse(null);
    }

    public String resolveDateColumn(
            List<Map<String, Object>> rows) {

        Map<String, Object> first = firstNonNullRow(rows);

        if (first == null) {
            return null;
        }

        return first.keySet().stream()
                .filter(Objects::nonNull)
                .filter(this::isDateColumn)
                .findFirst()
                .orElse(null);
    }

    public MeasureKind classifyMeasure(String column) {

        if (column == null || column.isBlank()) {
            return MeasureKind.CUSTOM;
        }

        String normalized = normalize(column);

        if (NON_ADDITIVE_PATTERN.matcher(normalized).find()) {
            return MeasureKind.RATIO_OR_RATE;
        }

        if (containsAny(normalized, preferredTokens)) {
            return MeasureKind.ADDITIVE_PRIMARY;
        }

        if (VOLUME_PATTERN.matcher(normalized).find()
                || containsAny(normalized, deprioritizedTokens)) {
            return MeasureKind.ADDITIVE_VOLUME;
        }

        return MeasureKind.CUSTOM;
    }

    public boolean isAdditive(String column) {

        MeasureKind kind = classifyMeasure(column);

        return kind == MeasureKind.ADDITIVE_PRIMARY
                || kind == MeasureKind.ADDITIVE_VOLUME;
    }

    public boolean isIdentifier(String column) {

        return column != null
                && IDENTIFIER_PATTERN.matcher(
                normalize(column)
        ).find();
    }

    public boolean isDateColumn(String column) {

        return column != null
                && DATE_PATTERN.matcher(
                normalize(column)
        ).find();
    }

    public boolean hasNumericValues(
            List<Map<String, Object>> rows,
            String column) {

        if (rows == null || column == null) {
            return false;
        }

        return rows.stream()
                .filter(Objects::nonNull)
                .anyMatch(row ->
                        toBigDecimal(row.get(column)) != null
                );
    }

    private int structuralTier(String column) {

        return switch (classifyMeasure(column)) {
            case ADDITIVE_PRIMARY -> 0;
            case ADDITIVE_VOLUME -> 1;
            case RATIO_OR_RATE -> 2;
            case CUSTOM -> 3;
        };
    }

    private BigDecimal averageAbs(
            List<Map<String, Object>> rows,
            String column) {

        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;

        if (rows == null) {
            return sum;
        }

        for (Map<String, Object> row : rows) {

            if (row == null) {
                continue;
            }

            BigDecimal value = toBigDecimal(row.get(column));

            if (value != null) {
                sum = sum.add(value.abs());
                count++;
            }
        }

        if (count == 0) {
            return BigDecimal.ZERO;
        }

        return sum.divide(
                BigDecimal.valueOf(count),
                MathContext.DECIMAL64
        );
    }

    private String normalize(String value) {

        return value.toLowerCase(Locale.ROOT)
                .replaceAll("([a-z])([A-Z])", "$1_$2")
                .replace('-', '_')
                .replace(' ', '_');
    }

    private boolean containsAny(
            String value,
            Set<String> tokens) {

        return tokens.stream()
                .anyMatch(token ->
                        !token.isBlank()
                                && value.contains(token)
                );
    }

    private Set<String> parseTokens(String raw) {

        if (raw == null || raw.isBlank()) {
            return Set.of();
        }

        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    public static Map<String, Object> firstNonNullRow(
            List<Map<String, Object>> rows) {

        if (rows == null || rows.isEmpty()) {
            return null;
        }

        return rows.stream()
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    public static BigDecimal toBigDecimal(Object value) {

        if (value == null) {
            return null;
        }

        if (value instanceof BigDecimal bd) {
            return bd;
        }

        if (value instanceof java.math.BigInteger bi) {
            return new BigDecimal(bi);
        }

        if (value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long) {

            return BigDecimal.valueOf(
                    ((Number) value).longValue()
            );
        }

        if (value instanceof Number number) {

            double numeric = number.doubleValue();

            return Double.isFinite(numeric)
                    ? BigDecimal.valueOf(numeric)
                    : null;
        }

        if (value instanceof CharSequence text) {

            String normalized = text.toString().trim();

            if (normalized.isEmpty()) {
                return null;
            }

            try {
                return new BigDecimal(normalized);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        return null;
    }
}