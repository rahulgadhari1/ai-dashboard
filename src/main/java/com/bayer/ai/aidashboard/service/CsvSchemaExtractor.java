package com.bayer.ai.aidashboard.service;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.springframework.stereotype.Service;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Service
public class CsvSchemaExtractor {

    public List<String> extract(Path file) {

        try (
                Reader reader =
                        Files.newBufferedReader(file);

                CSVParser parser =
                        CSVFormat.DEFAULT
                                .builder()
                                .setHeader()
                                .setSkipHeaderRecord(true)
                                .build()
                                .parse(reader)
        ) {

            return new ArrayList<>(
                    parser.getHeaderMap().keySet());

        } catch (Exception ex) {

            throw new RuntimeException(
                    "CSV schema extraction failed",
                    ex);
        }
    }
}