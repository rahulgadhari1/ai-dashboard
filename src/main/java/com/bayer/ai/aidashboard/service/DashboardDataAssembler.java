package com.bayer.ai.aidashboard.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;

@Service
@Slf4j
@SuppressWarnings({"rawtypes", "unchecked"})
public class DashboardDataAssembler {

    public Map buildDatasets(List records, Map kpis) {
        return buildDatasets(null, records, kpis);
    }

    public Map buildDatasets(String prompt, List records, Map kpis) {
        Map datasets = new LinkedHashMap();
        datasets.put("tableData", records == null ? Collections.emptyList() : records);
        datasets.put("kpis", kpis == null ? Collections.emptyMap() : kpis);

        if (records == null || records.isEmpty()) {
            return datasets;
        }

        Set columns = new LinkedHashSet();
        for (Object item : records) {
            if (item instanceof Map row) {
                columns.addAll(row.keySet());
            }
        }

        List measureCols = new ArrayList();
        String timeCol = null;
        String seriesCol = null;

        for (Object colObj : columns) {
            String col = String.valueOf(colObj);
            Object sample = firstNonNull(records, col);
            if (sample == null) continue;
            String lower = col.toLowerCase(Locale.ROOT);
            if (sample instanceof Number) {
                measureCols.add(col);
            } else if (timeCol == null && (isDateLike(sample)
                    || lower.contains("month") || lower.contains("year") || lower.contains("date")
                    || lower.contains("week") || lower.contains("quarter") || lower.contains("day")
                    || lower.contains("period") || lower.contains("time"))) {
                timeCol = col;
            } else if (seriesCol == null) {
                seriesCol = col;
            }
        }

        if (timeCol != null && !measureCols.isEmpty()) {
            String measureCol = selectMeasureColumn(prompt, measureCols);
            List labels = new ArrayList();
            Set labelSet = new LinkedHashSet();

            for (Object item : records) {
                if (!(item instanceof Map row)) continue;
                String lbl = formatLabel(row.get(timeCol));
                if (labelSet.add(lbl)) {
                    labels.add(lbl);
                }
            }

            List seriesList = new ArrayList();
            if (seriesCol != null) {
                Map seriesMap = new LinkedHashMap();
                for (Object item : records) {
                    if (!(item instanceof Map row)) continue;
                    String sKey = row.get(seriesCol) == null ? "Other" : String.valueOf(row.get(seriesCol));
                    String lbl = formatLabel(row.get(timeCol));
                    BigDecimal val = toBigDecimal(row.get(measureCol));
                    Map perLabel = (Map) seriesMap.computeIfAbsent(sKey, ignored -> new LinkedHashMap());
                    BigDecimal prev = (BigDecimal) perLabel.getOrDefault(lbl, BigDecimal.ZERO);
                    perLabel.put(lbl, prev.add(val));
                }

                for (Object entryObj : seriesMap.entrySet()) {
                    Map.Entry entry = (Map.Entry) entryObj;
                    Map perLabel = (Map) entry.getValue();
                    List values = new ArrayList();
                    for (Object lblObj : labels) {
                        values.add(perLabel.getOrDefault(lblObj, BigDecimal.ZERO));
                    }
                    Map seriesItem = new LinkedHashMap();
                    seriesItem.put("name", entry.getKey());
                    seriesItem.put("label", entry.getKey());
                    seriesItem.put("data", values);
                    seriesList.add(seriesItem);
                }

                String resolvedType = seriesList.size() > 1 ? "MULTI_LINE_CHART" : "LINE_CHART";
                datasets.put("chartType", resolvedType);
                datasets.put("seriesDimension", seriesCol);
                log.info("Assembled chartType={}, timeCol={}, seriesCol={}, measureCol={}, labels={}, seriesCount={}",
                        resolvedType, timeCol, seriesCol, measureCol, labels.size(), seriesList.size());
            } else {
                Map totals = new LinkedHashMap();
                for (Object item : records) {
                    if (!(item instanceof Map row)) continue;
                    String lbl = formatLabel(row.get(timeCol));
                    BigDecimal prev = (BigDecimal) totals.getOrDefault(lbl, BigDecimal.ZERO);
                    totals.put(lbl, prev.add(toBigDecimal(row.get(measureCol))));
                }
                List values = new ArrayList();
                for (Object lblObj : labels) {
                    values.add(totals.getOrDefault(lblObj, BigDecimal.ZERO));
                }
                Map seriesItem = new LinkedHashMap();
                seriesItem.put("name", measureCol);
                seriesItem.put("label", measureCol);
                seriesItem.put("data", values);
                seriesList.add(seriesItem);

                datasets.put("chartType", "LINE_CHART");
                log.info("Assembled single-series LINE_CHART. timeCol={}, measureCol={}, labels={}",
                        timeCol, measureCol, labels.size());
            }

            datasets.put("xAxis", timeCol);
            datasets.put("yAxis", measureCol);
            datasets.put("labels", labels);
            datasets.put("series", seriesList);
        }

        return datasets;
    }

    private String selectMeasureColumn(String prompt, List measureCols) {
        String fallback = String.valueOf(measureCols.get(0));
        if (prompt == null || prompt.isBlank() || measureCols.size() == 1) {
            return fallback;
        }

        String normalizedPrompt = " " + prompt.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ") + " ";
        String bestCol = fallback;
        int bestScore = 0;

        for (Object colObj : measureCols) {
            String col = String.valueOf(colObj);
            int score = 0;
            for (String token : col.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
                if (token.length() < 3 || "total".equals(token)) {
                    continue;
                }
                if (normalizedPrompt.contains(" " + token + " ") || normalizedPrompt.contains(" " + token + "s ")) {
                    score++;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestCol = col;
            }
        }
        return bestCol;
    }

    private boolean isDateLike(Object value) {
        return value instanceof Date
                || value instanceof LocalDate
                || value instanceof LocalDateTime
                || value instanceof OffsetDateTime
                || value instanceof Instant;
    }

    private Object firstNonNull(List records, String col) {
        for (Object item : records) {
            if (item instanceof Map row && row.get(col) != null) {
                return row.get(col);
            }
        }
        return null;
    }

    private String formatLabel(Object value) {
        if (value == null) return "";
        String s = String.valueOf(value).trim();
        if (s.length() >= 10 && s.charAt(4) == '-' && s.charAt(7) == '-') {
            return s.substring(0, 10);
        }
        return s;
    }

    private BigDecimal toBigDecimal(Object value) {
        if (value == null) return BigDecimal.ZERO;
        if (value instanceof BigDecimal bd) return bd;
        if (value instanceof BigInteger bi) return new BigDecimal(bi);
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }
}