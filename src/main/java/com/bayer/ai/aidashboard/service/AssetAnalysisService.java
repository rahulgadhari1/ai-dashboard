package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.FileProfile;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;

@Service
@RequiredArgsConstructor
public class AssetAnalysisService {

    private final CsvSchemaExtractor csvSchemaExtractor;

    private final ExcelSchemaExtractor excelSchemaExtractor;

    private final FileProfilingService
            profilingService;

    private final LocalFileConnector
            localFileConnector;

    public Map<String,Object> analyze(
            String path) {

        try {

            Path file =
                    Path.of(path);

            String lower =
                    path.toLowerCase();

            List<String> columns;

            if (lower.endsWith(".csv")) {

                columns =
                        csvSchemaExtractor.extract(file);

            } else if (
                    lower.endsWith(".xlsx")
                            || lower.endsWith(".xls")) {

                columns =
                        excelSchemaExtractor.extract(file);

            } else {

                columns =
                        Collections.emptyList();
            }

            FileProfile profile =
                    profilingService.profile(path);

            Map<String,Object> response =
                    new LinkedHashMap<>();

            response.put(
                    "fileName",
                    file.getFileName().toString());

            response.put(
                    "path",
                    path);

            response.put(
                    "columns",
                    columns);

            response.put(
                    "profile",
                    profile);

            if (lower.endsWith(".csv")) {

                response.put(
                        "preview",
                        localFileConnector
                                .previewCsv(
                                        file,
                                        20));
            }

            return response;

        } catch (Exception ex) {

            throw new RuntimeException(
                    "Analysis failed",
                    ex);
        }
    }
}