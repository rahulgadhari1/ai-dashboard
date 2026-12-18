package com.bayer.ai.aidashboard.controller;

import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

@RestController
@RequestMapping("/api/files")
@CrossOrigin(origins = "*")
public class FileController {

    @GetMapping("/download")
    public ResponseEntity<Resource> downloadFile(
            @RequestParam String path) throws Exception {

        String decoded =
                URLDecoder.decode(
                        path,
                        StandardCharsets.UTF_8);

        Path filePath = Paths.get(decoded);

        if (!Files.exists(filePath)) {
            return ResponseEntity.notFound().build();
        }

        Resource resource =
                new UrlResource(
                        filePath.toUri());

        return ResponseEntity.ok()
                .header(
                        HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" +
                                filePath.getFileName() +
                                "\"")
                .contentLength(
                        Files.size(filePath))
                .contentType(
                        MediaType.APPLICATION_OCTET_STREAM)
                .body(resource);
    }
}