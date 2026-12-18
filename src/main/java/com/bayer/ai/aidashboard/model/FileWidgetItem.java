package com.bayer.ai.aidashboard.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class FileWidgetItem {

    private String fileName;

    private String downloadUrl;

    private long size;

    private String type;
}