package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.ColumnRole;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class ColumnClassifier {

    private final SchemaMetadataService metadataService;

    public ColumnRole classify(
            String columnName,
            Object sampleValue) {

        if (columnName == null) {
            return ColumnRole.DIMENSION;
        }

        String normalizedColumn =
                normalize(columnName);

        /*
         * Metadata cache first
         */
        ColumnRole cachedRole =
                metadataService.getCachedRole(
                        normalizedColumn);

        if (cachedRole != null
                && cachedRole != ColumnRole.NUMERIC_DIMENSION) {

            return cachedRole;
        }

        /*
         * Column name based temporal detection
         */
        if (isTimeColumn(normalizedColumn)) {
            return ColumnRole.TIME;
        }

        /*
         * Runtime temporal detection
         */
        if (sampleValue instanceof Timestamp
                || sampleValue instanceof Date
                || sampleValue instanceof LocalDate
                || sampleValue instanceof LocalDateTime) {

            return ColumnRole.TIME;
        }

        /*
         * Numeric detection
         */
        if (sampleValue instanceof Number) {

            if (isMetricColumn(normalizedColumn)) {
                return ColumnRole.METRIC;
            }

            return ColumnRole.NUMERIC_DIMENSION;
        }

        return ColumnRole.DIMENSION;
    }

    private boolean isTimeColumn(
            String column) {

        return column.contains("date")
                || column.contains("time")
                || column.contains("timestamp")
                || column.contains("month")
                || column.contains("year")
                || column.contains("quarter")
                || column.contains("week")
                || column.contains("day")
                || column.contains("period")
                || column.contains("calendar")
                || column.contains("fiscal");
    }

    private boolean isMetricColumn(
            String column) {

        return isAggregationColumn(column)

                || column.contains("sales")
                || column.contains("revenue")
                || column.contains("amount")
                || column.contains("profit")
                || column.contains("margin")
                || column.contains("cost")
                || column.contains("expense")
                || column.contains("spend")
                || column.contains("budget")

                || column.contains("volume")
                || column.contains("quantity")
                || column.contains("units")

                || column.contains("count")
                || column.contains("total")

                || column.contains("percentage")
                || column.contains("pct")
                || column.contains("share")
                || column.contains("ratio")
                || column.contains("contribution")

                || column.contains("growth")
                || column.contains("growth_rate")
                || column.contains("growth_percentage")

                || column.contains("score")
                || column.contains("index")
                || column.contains("roi")
                || column.contains("kpi")

                || column.contains("impressions")
                || column.contains("clicks")
                || column.contains("conversions")
                || column.contains("reach")
                || column.contains("engagement");
    }

    private boolean isAggregationColumn(
            String column) {

        return column.startsWith("sum")
                || column.startsWith("count")
                || column.startsWith("avg")
                || column.startsWith("min")
                || column.startsWith("max")

                || column.contains("_sum")
                || column.contains("_count")
                || column.contains("_avg")
                || column.contains("_min")
                || column.contains("_max")

                || column.contains("total_")
                || column.contains("avg_")
                || column.contains("count_")
                || column.contains("sum_");
    }

    private String normalize(
            String value) {

        return value == null
                ? ""
                : value.toLowerCase().trim();
    }
}