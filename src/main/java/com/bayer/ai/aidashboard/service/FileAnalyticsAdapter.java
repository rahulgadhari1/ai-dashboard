package com.bayer.ai.aidashboard.service;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileReader;
import java.util.*;

@Service
@Slf4j
public class FileAnalyticsAdapter {

    public List<Map<String, Object>> read(String path) {

        String lower = path.toLowerCase();

        if (lower.endsWith(".csv")) {
            return readCsv(path);
        }

        if (lower.endsWith(".xlsx")
                || lower.endsWith(".xls")) {

            return readExcel(path);
        }

        throw new RuntimeException(
                "Unsupported file type: " + path);
    }

    private List<Map<String, Object>> readCsv(
            String path) {

        List<Map<String, Object>> rows =
                new ArrayList<>();

        try (
                FileReader reader =
                        new FileReader(path);

                CSVParser parser =
                        CSVFormat.DEFAULT
                                .builder()
                                .setHeader()
                                .setSkipHeaderRecord(true)
                                .build()
                                .parse(reader)
        ) {

            List<String> headers =
                    new ArrayList<>(
                            parser.getHeaderMap()
                                    .keySet());

            for (CSVRecord record : parser) {

                Map<String, Object> row =
                        new LinkedHashMap<>();

                for (String header : headers) {

                    String value =
                            record.get(header);

                    row.put(
                            header,
                            convertValue(value));
                }

                rows.add(row);
            }

        } catch (Exception ex) {

            log.error(
                    "CSV loading failed",
                    ex);

            throw new RuntimeException(
                    "Unable to read csv",
                    ex);
        }

        return rows;
    }

    private List<Map<String, Object>> readExcel(
            String path) {

        List<Map<String, Object>> rows =
                new ArrayList<>();

        try (Workbook workbook =
                     WorkbookFactory.create(
                             new File(path))) {

            Sheet sheet =
                    workbook.getSheetAt(0);

            if (sheet == null ||
                    sheet.getPhysicalNumberOfRows() == 0) {

                return rows;
            }

            Row headerRow =
                    sheet.getRow(0);

            List<String> headers =
                    new ArrayList<>();

            for (Cell cell : headerRow) {

                headers.add(
                        getCellValue(cell)
                                .toString()
                                .trim());
            }

            for (int r = 1;
                 r <= sheet.getLastRowNum();
                 r++) {

                Row dataRow =
                        sheet.getRow(r);

                if (dataRow == null) {
                    continue;
                }

                Map<String, Object> row =
                        new LinkedHashMap<>();

                for (int c = 0;
                     c < headers.size();
                     c++) {

                    Cell cell =
                            dataRow.getCell(
                                    c,
                                    Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);

                    Object value =
                            cell == null
                                    ? null
                                    : getCellValue(cell);

                    row.put(
                            headers.get(c),
                            value);
                }

                rows.add(row);
            }

        } catch (Exception ex) {

            log.error(
                    "Excel loading failed",
                    ex);

            throw new RuntimeException(
                    "Unable to read excel",
                    ex);
        }

        return rows;
    }

    private Object getCellValue(Cell cell) {

        switch (cell.getCellType()) {

            case STRING:
                return cell.getStringCellValue().trim();

            case NUMERIC:

                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getDateCellValue();
                }

                double numeric =
                        cell.getNumericCellValue();

                if (numeric == Math.floor(numeric)) {
                    return (long) numeric;
                }

                return numeric;

            case BOOLEAN:
                return cell.getBooleanCellValue();

            case FORMULA:

                try {

                    return cell.getNumericCellValue();

                } catch (Exception ex) {

                    return cell.getStringCellValue();
                }

            case BLANK:
                return null;

            default:
                return cell.toString();
        }
    }

    private Object convertValue(String value) {

        if (value == null ||
                value.isBlank()) {

            return null;
        }

        value = value.trim();

        try {

            if (value.matches("-?\\d+")) {
                return Long.parseLong(value);
            }

            if (value.matches("-?\\d+\\.\\d+")) {
                return Double.parseDouble(value);
            }

            return value;

        } catch (Exception ex) {

            return value;
        }
    }
}