package com.bayer.ai.aidashboard.model;

import lombok.*;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DiscoveryResult {

    private String source;

    private String name;

    private String path;

    private double score;
}