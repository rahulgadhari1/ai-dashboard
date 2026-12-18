package com.bayer.ai.aidashboard.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class JoinNode {

    private String currentTable;

    private ForeignKeyRelation relation;

    private JoinNode parent;
}