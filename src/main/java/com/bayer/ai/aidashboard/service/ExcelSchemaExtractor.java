package com.bayer.ai.aidashboard.service;

import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@Service
public class ExcelSchemaExtractor {

    public List<String> extract(Path file) {

        try (Workbook workbook =
                     WorkbookFactory.create(file.toFile())) {

            Sheet sheet =
                    workbook.getSheetAt(0);

            Row header =
                    sheet.getRow(0);

            List<String> columns =
                    new ArrayList<>();

            if (header == null) {
                return columns;
            }

            for (Cell cell : header) {

                columns.add(
                        cell.toString().trim());
            }

            return columns;

        } catch (Exception ex) {

            throw new RuntimeException(
                    "Excel schema extraction failed",
                    ex);
        }
    }
}