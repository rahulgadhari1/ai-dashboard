package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.entity.DataAssetEntity;
import com.bayer.ai.aidashboard.repository.DataAssetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
@Slf4j
public class FileDiscoveryService {

    private final DataAssetRepository repository;

    @Value("${app.file-discovery.enabled:true}")
    private boolean enabled;

    @Value("${app.file-discovery.roots:}")
    private List<String> roots;

    @Scheduled(
            initialDelay = 15000,
            fixedDelay = 300000)
    public void scanDirectories() {

        if (!enabled) {
            return;
        }

        log.info("Starting file discovery");

        for (String root : roots) {

            try {

                Path rootPath =
                        Paths.get(root);

                if (!Files.exists(rootPath)) {
                    continue;
                }

                try (Stream<Path> stream =
                             Files.walk(rootPath)) {

                    stream.filter(Files::isRegularFile)
                            .forEach(this::persistAsset);
                }

            } catch (Exception ex) {

                log.error(
                        "Discovery failed",
                        ex);
            }
        }
    }

    private void persistAsset(Path path) {

        try {

            DataAssetEntity entity =
                    repository.findByPath(
                                    path.toString())
                            .orElse(
                                    DataAssetEntity.builder()
                                            .build());

            entity.setAssetName(
                    path.getFileName()
                            .toString());

            entity.setPath(
                    path.toString());

            entity.setAssetType(
                    determineType(path));

            entity.setSourceType(
                    "LOCAL_FILE");

            entity.setSizeBytes(
                    Files.size(path));

            entity.setModifiedDate(
                    LocalDateTime.now());

            repository.save(entity);

        } catch (Exception ex) {

            log.error(
                    "Asset save failed",
                    ex);
        }
    }

    private String determineType(
            Path path) {

        String file =
                path.toString()
                        .toLowerCase();

        if (file.endsWith(".csv"))
            return "CSV";

        if (file.endsWith(".xlsx"))
            return "EXCEL";

        if (file.endsWith(".xls"))
            return "EXCEL";

        if (file.endsWith(".json"))
            return "JSON";

        if (file.endsWith(".xml"))
            return "XML";

        return "OTHER";
    }
}