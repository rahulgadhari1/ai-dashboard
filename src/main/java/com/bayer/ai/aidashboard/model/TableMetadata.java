package com.bayer.ai.aidashboard.model;

import java.util.ArrayList;
import java.util.List;

public class TableMetadata {

    private String tableName;

    private List<ColumnMetadata> columns =
            new ArrayList<>();

    private List<RelationshipMetadata>
            relationships =
            new ArrayList<>();

    public String getTableName() {
        return tableName;
    }

    public void setTableName(
            String tableName) {

        this.tableName = tableName;
    }

    public List<ColumnMetadata> getColumns() {
        return columns;
    }

    public void setColumns(
            List<ColumnMetadata> columns) {

        this.columns = columns;
    }

    public List<RelationshipMetadata>
    getRelationships() {

        return relationships;
    }

    public void setRelationships(
            List<RelationshipMetadata> relationships) {

        this.relationships =
                relationships;
    }
}