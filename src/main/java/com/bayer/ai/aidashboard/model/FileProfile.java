package com.bayer.ai.aidashboard.model;

import lombok.Data;

@Data
public class FileProfile {

    private long rowCount;

    private long columnCount;

    private long nullCount;

    private long duplicateCount;
}