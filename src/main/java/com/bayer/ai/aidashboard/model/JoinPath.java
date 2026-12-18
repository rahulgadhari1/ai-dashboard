package com.bayer.ai.aidashboard.model;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Data
@Builder
public class JoinPath {

    @Builder.Default
    private List<ForeignKeyRelation> relations =
            new ArrayList<>();

    public boolean isEmpty() {

        return relations == null
                || relations.isEmpty();
    }

    public int length() {

        return relations.size();
    }

    public String asPromptText() {

        return relations.stream()
                .map(ForeignKeyRelation::joinExpression)
                .collect(Collectors.joining("\n"));
    }
}