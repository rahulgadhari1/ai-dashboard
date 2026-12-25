package com.bayer.ai.aidashboard.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.IOException;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class WidgetDefinition {

    // ==========================================
    // Widget Identification
    // ==========================================

    private String widgetId;

    private String title;

    private String type;

    private String dataSource;

    // ==========================================
    // KPI Configuration
    // ==========================================

    private String metric;

    @JsonProperty("valueField")
    @JsonAlias({"value_field", "valuefield"})
    private String valueField;

    private String aggregation;

    // ==========================================
    // Widget Dimensions
    // ==========================================

    @JsonDeserialize(using = LenientGridDimensionDeserializer.class)
    private Integer width;

    @JsonDeserialize(using = LenientGridDimensionDeserializer.class)
    private Integer height;

    // ==========================================
    // Chart Axis Configuration
    // ==========================================

    @JsonProperty("xAxis")
    @JsonAlias({"xaxis", "x_axis"})
    private String xAxis;

    @JsonProperty("yAxis")
    @JsonAlias({"yaxis", "y_axis"})
    @JsonFormat(
            with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY
    )
    private List<String> yAxis;

    // ==========================================
    // Multi-Series Configuration
    // ==========================================

    @JsonProperty("seriesField")
    @JsonAlias({"series_field", "seriesfield"})
    private String seriesField;

    // ==========================================
    // Additional Chart Configuration
    // ==========================================

    private Boolean drillDown;

    private String chartCategory;

    // ==========================================
    // Table Configuration
    // ==========================================

    private List<String> columns;

    public static class LenientGridDimensionDeserializer extends JsonDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            String raw = p.getValueAsString();
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String trimmed = raw.trim();
            if (trimmed.endsWith("%")) {
                try {
                    double pct = Double.parseDouble(trimmed.substring(0, trimmed.length() - 1).trim());
                    return Math.max(1, Math.min(12, (int) Math.round(pct / 100.0 * 12.0)));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
            try {
                return (int) Math.round(Double.parseDouble(trimmed));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
    }
}