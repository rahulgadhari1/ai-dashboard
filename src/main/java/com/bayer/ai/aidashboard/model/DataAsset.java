package com.bayer.ai.aidashboard.model;

import lombok.*;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DataAsset {

    private Long id;

    private String assetName;

    private AssetType assetType;

    private SourceType sourceType;

    private String path;

    private Long sizeBytes;

    private LocalDateTime modifiedDate;

    private List<String> columns;
}