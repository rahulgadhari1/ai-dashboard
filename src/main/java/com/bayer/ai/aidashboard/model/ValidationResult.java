package com.bayer.ai.aidashboard.model;

import lombok.Builder;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
@Builder
public class ValidationResult {

    private boolean valid;

    @Builder.Default
    private List<String> errors = new ArrayList<>();

    public static ValidationResult success() {

        return ValidationResult.builder()
                .valid(true)
                .build();
    }

    public static ValidationResult failure(
            List<String> errors) {

        return ValidationResult.builder()
                .valid(false)
                .errors(errors)
                .build();
    }

    public static ValidationResult failure(
            String error) {

        return ValidationResult.builder()
                .valid(false)
                .errors(List.of(error))
                .build();
    }
}