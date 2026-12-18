package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.config.FileDiscoveryProperties;
import com.bayer.ai.aidashboard.entity.DataAssetEntity;
import com.bayer.ai.aidashboard.repository.DataAssetRepository;
import jakarta.annotation.PostConstruct;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
@Slf4j
public class AssetCatalogService {

    private final DataAssetRepository repository;

    private final FileDiscoveryProperties properties;

    @PostConstruct
    public void initializeCatalog() {

        log.info("Starting asset catalog initialization");

        refreshCatalog();

        log.info("Asset catalog initialization completed");
    }

    @Transactional
    public void refreshCatalog() {

        log.info("Refreshing asset catalog");

        Map<String, DataAssetEntity> existing =
                repository.findAll()
                        .stream()
                        .collect(
                                Collectors.toMap(
                                        DataAssetEntity::getPath,
                                        a -> a));

        Set<String> discovered =
                new HashSet<>();

        for (String root :
                properties.getRoots()) {

            scanRoot(
                    root,
                    existing,
                    discovered);
        }

        removeDeletedAssets(
                existing,
                discovered);

        log.info("Asset catalog refresh completed");
    }

    public long refreshAndCount() {

        refreshCatalog();

        return repository.count();
    }

    private void scanRoot(
            String root,
            Map<String, DataAssetEntity> existing,
            Set<String> discovered) {

        try {

            Path rootPath =
                    Paths.get(root);

            if (!Files.exists(rootPath)) {

                log.warn(
                        "Root not found {}",
                        root);

                return;
            }

            try (Stream<Path> stream =
                         Files.walk(rootPath)) {

                stream.filter(Files::isRegularFile)
                        .forEach(
                                file -> processFile(
                                        file,
                                        existing,
                                        discovered));
            }

        } catch (Exception ex) {

            log.error(
                    "Root scan failed {}",
                    root,
                    ex);
        }
    }

    private void processFile(
            Path file,
            Map<String, DataAssetEntity> existing,
            Set<String> discovered) {

        try {

            String fullPath =
                    file.toAbsolutePath()
                            .toString();

            discovered.add(fullPath);

            DataAssetEntity asset =
                    existing.get(fullPath);

            if (asset == null) {

                asset =
                        DataAssetEntity.builder()
                                .path(fullPath)
                                .build();

                log.info(
                        "New asset discovered {}",
                        fullPath);
            }

            asset.setAssetName(
                    file.getFileName()
                            .toString());

            asset.setAssetType(
                    determineType(file));

            asset.setSourceType(
                    "LOCAL");

            asset.setSizeBytes(
                    Files.size(file));

            asset.setModifiedDate(
                    LocalDateTime.now());

            repository.save(asset);

        } catch (Exception ex) {

            log.error(
                    "Asset indexing failed {}",
                    file,
                    ex);
        }
    }

    private void removeDeletedAssets(
            Map<String, DataAssetEntity> existing,
            Set<String> discovered) {

        for (DataAssetEntity asset :
                existing.values()) {

            if (!discovered.contains(
                    asset.getPath())) {

                repository.delete(asset);

                log.info(
                        "Removed deleted asset {}",
                        asset.getPath());
            }
        }
    }

    private String determineType(
            Path file) {

        String name =
                file.getFileName()
                        .toString()
                        .toLowerCase();

        if (name.endsWith(".csv")) {
            return "CSV";
        }

        if (name.endsWith(".xlsx")
                || name.endsWith(".xls")) {

            return "EXCEL";
        }

        if (name.endsWith(".pdf")) {
            return "PDF";
        }

        if (name.endsWith(".json")) {
            return "JSON";
        }

        return "FILE";
    }
}