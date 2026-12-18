package com.bayer.ai.aidashboard.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "data_assets")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DataAssetEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String assetName;

    private String assetType;

    private String sourceType;

    @Column(length = 2000)
    private String path;

    private Long sizeBytes;

    private LocalDateTime modifiedDate;
}