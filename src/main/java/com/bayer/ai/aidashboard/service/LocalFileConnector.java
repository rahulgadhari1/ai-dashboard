package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.config.FileDiscoveryProperties;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
@Slf4j
public class LocalFileConnector {

    private final FileDiscoveryProperties properties;

    @PostConstruct
    public void init() {

        log.info(
                "Configured roots = {}",
                properties.getRoots());
    }

    /**
     * Flexible search.
     * Example:
     * sales nov
     * sales_nov
     * SALES-NOV
     *
     * all match sales_nov.csv
     */
    public List<Path> searchFiles(String keyword) {

        log.info(
                "searchFiles called with keyword : {}",
                keyword);

        List<Path> files =
                new ArrayList<>();

        String searchTerm =
                normalize(keyword);

        for (String root :
                properties.getRoots()) {

            try {

                log.info(
                        "Searching root: {}",
                        root);

                Path rootPath =
                        Paths.get(root);

                log.info(
                        "Exists: {}",
                        Files.exists(rootPath));

                if (!Files.exists(rootPath)) {
                    continue;
                }

                try (Stream<Path> stream =
                             Files.walk(rootPath)) {

                    stream.filter(Files::isRegularFile)
                            .filter(path -> {

                                String fileName =
                                        normalize(
                                                path.getFileName()
                                                        .toString());

                                return fileName.contains(
                                        searchTerm);
                            })
                            .forEach(files::add);
                }

            } catch (Exception ex) {

                log.error(
                        "File search failed : {}",
                        root,
                        ex);
            }
        }

        log.info(
                "Matched files : {}",
                files.size());

        return files;
    }

    /**
     * Exact filename lookup after LLM resolution.
     */
    public List<Path> searchByExactFileName(
            String fileName) {

        List<Path> files =
                new ArrayList<>();

        for (String root :
                properties.getRoots()) {

            try {

                Path rootPath =
                        Paths.get(root);

                if (!Files.exists(rootPath)) {
                    continue;
                }

                try (Stream<Path> stream =
                             Files.walk(rootPath)) {

                    stream.filter(Files::isRegularFile)
                            .filter(path ->
                                    path.getFileName()
                                            .toString()
                                            .equalsIgnoreCase(
                                                    fileName))
                            .forEach(files::add);
                }

            } catch (Exception ex) {

                log.error(
                        "Exact search failed : {}",
                        root,
                        ex);
            }
        }

        return files;
    }

    /**
     * Returns every available filename.
     * Used by FileResolutionService.
     */
    public List<String> listAvailableFiles() {

        List<String> files =
                new ArrayList<>();

        for (String root :
                properties.getRoots()) {

            try {

                Path rootPath =
                        Paths.get(root);

                if (!Files.exists(rootPath)) {
                    continue;
                }

                try (Stream<Path> stream =
                             Files.walk(rootPath)) {

                    stream.filter(Files::isRegularFile)
                            .forEach(path ->
                                    files.add(
                                            path.getFileName()
                                                    .toString()));
                }

            } catch (Exception ex) {

                log.error(
                        "File listing failed : {}",
                        root,
                        ex);
            }
        }

        return files;
    }

    public Optional<Path> getFile(String path) {

        Path file =
                Paths.get(path);

        if (Files.exists(file)) {

            return Optional.of(file);
        }

        return Optional.empty();
    }

    /**
     * CSV preview.
     */
    public List<Map<String, Object>> previewCsv(
            Path path,
            int limit) {

        List<Map<String, Object>> rows =
                new ArrayList<>();

        try {

            List<String> lines =
                    Files.readAllLines(path);

            if (lines.isEmpty()) {
                return rows;
            }

            String[] headers =
                    lines.get(0).split(",");

            for (int i = 1;
                 i < Math.min(
                         lines.size(),
                         limit + 1);
                 i++) {

                String[] values =
                        lines.get(i).split(",");

                Map<String, Object> row =
                        new LinkedHashMap<>();

                for (int j = 0;
                     j < Math.min(
                             headers.length,
                             values.length);
                     j++) {

                    row.put(
                            headers[j].trim(),
                            values[j].trim());
                }

                rows.add(row);
            }

        } catch (Exception ex) {

            log.error(
                    "CSV preview failed",
                    ex);
        }

        return rows;
    }

    /**
     * Normalization used by searchFiles.
     */
    private String normalize(
            String value) {

        if (value == null) {
            return "";
        }

        return value.toLowerCase()
                .replace(".csv", "")
                .replace(".xlsx", "")
                .replace(".xls", "")
                .replace(".pdf", "")
                .replace("_", "")
                .replace("-", "")
                .replace(" ", "")
                .trim();
    }
}