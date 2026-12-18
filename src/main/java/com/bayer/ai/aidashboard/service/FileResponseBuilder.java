package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.model.FileWidgetItem;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

@Component
public class FileResponseBuilder {

    public FileWidgetItem build(Path file) {

        String encodedPath =
                URLEncoder.encode(
                        file.toString(),
                        StandardCharsets.UTF_8);

        return new FileWidgetItem(
                file.getFileName().toString(),
                "/api/files/download?path=" + encodedPath,
                file.toFile().length(),
                getFileType(file)
        );
    }

    private String getFileType(Path path) {

        String file =
                path.getFileName()
                        .toString()
                        .toLowerCase();

        if (file.endsWith(".csv"))
            return "CSV";

        if (file.endsWith(".xlsx"))
            return "EXCEL";

        if (file.endsWith(".xls"))
            return "EXCEL";

        if (file.endsWith(".pdf"))
            return "PDF";

        return "FILE";
    }
}