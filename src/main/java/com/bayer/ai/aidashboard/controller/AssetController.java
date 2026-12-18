package com.bayer.ai.aidashboard.controller;

import com.bayer.ai.aidashboard.entity.DataAssetEntity;
import com.bayer.ai.aidashboard.repository.DataAssetRepository;
import com.bayer.ai.aidashboard.service.AssetCatalogService;
import com.bayer.ai.aidashboard.service.AssetAnalysisService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/assets")
@RequiredArgsConstructor
public class AssetController {

    private final AssetCatalogService assetCatalogService;

    private final AssetAnalysisService assetAnalysisService;

    private final DataAssetRepository dataAssetRepository;

    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refreshCatalog() {

        long count =
                assetCatalogService.refreshAndCount();

        return ResponseEntity.ok(
                Map.of(
                        "success", true,
                        "message", "Asset catalog refreshed",
                        "assetCount", count
                ));
    }

    @GetMapping
    public ResponseEntity<List<DataAssetEntity>> getAssets() {

        return ResponseEntity.ok(
                dataAssetRepository.findAll());
    }

    @GetMapping("/search")
    public ResponseEntity<List<DataAssetEntity>> searchAssets(
            @RequestParam String keyword) {

        return ResponseEntity.ok(
                dataAssetRepository
                        .findByAssetNameContainingIgnoreCase(
                                keyword));
    }

    @GetMapping("/{id}")
    public ResponseEntity<DataAssetEntity> getAsset(
            @PathVariable Long id) {

        return dataAssetRepository
                .findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/analyze")
    public ResponseEntity<Map<String, Object>> analyzeFile(
            @RequestParam String path) {

        return ResponseEntity.ok(
                assetAnalysisService.analyze(path));
    }
}