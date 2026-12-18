package com.bayer.ai.aidashboard.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ForeignKeyRelation {

    private String sourceTable;

    private String sourceColumn;

    private String targetTable;

    private String targetColumn;

    public String joinExpression() {

        return sourceTable + "." + sourceColumn
                + " -> "
                + targetTable + "." + targetColumn;
    }
}