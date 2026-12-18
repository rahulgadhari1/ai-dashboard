package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.FileProfile;
import org.apache.commons.csv.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;

@Service
public class FileProfilingService {

    public FileProfile profile(String path) {

        String lower =
                path.toLowerCase();

        if (lower.endsWith(".csv")) {
            return profileCsv(path);
        }

        if (lower.endsWith(".xlsx")
                || lower.endsWith(".xls")) {

            return profileExcel(path);
        }

        return new FileProfile();
    }

    private FileProfile profileCsv(
            String path) {

        FileProfile profile =
                new FileProfile();

        try (
                Reader reader =
                        Files.newBufferedReader(
                                Path.of(path));

                CSVParser parser =
                        CSVFormat.DEFAULT
                                .builder()
                                .setHeader()
                                .setSkipHeaderRecord(true)
                                .build()
                                .parse(reader)
        ) {

            long rows = 0;

            for (CSVRecord ignored : parser) {
                rows++;
            }

            profile.setRowCount(rows);
            profile.setColumnCount(
                    parser.getHeaderMap()
                            .size());

        } catch (Exception ex) {

            throw new RuntimeException(ex);
        }

        return profile;
    }

    private FileProfile profileExcel(
            String path) {

        try (Workbook workbook =
                     WorkbookFactory.create(
                             new File(path))) {

            Sheet sheet =
                    workbook.getSheetAt(0);

            FileProfile profile =
                    new FileProfile();

            profile.setRowCount(
                    sheet.getPhysicalNumberOfRows());

            Row header =
                    sheet.getRow(0);

            profile.setColumnCount(
                    header == null
                            ? 0
                            : header.getPhysicalNumberOfCells());

            return profile;

        } catch (Exception ex) {

            throw new RuntimeException(ex);
        }
    }
}