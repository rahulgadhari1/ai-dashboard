package com.bayer.ai.aidashboard.repository;

import com.bayer.ai.aidashboard.entity.DataAssetEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface DataAssetRepository
        extends JpaRepository<DataAssetEntity, Long> {

    List<DataAssetEntity> findByAssetNameContainingIgnoreCase(
            String keyword);

    Optional<DataAssetEntity> findByPath(
            String path);

}