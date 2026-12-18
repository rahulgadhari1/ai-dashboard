package com.bayer.ai.aidashboard.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SqlValidationError {

    private String errorType;

    private String objectName;

    private String message;
}