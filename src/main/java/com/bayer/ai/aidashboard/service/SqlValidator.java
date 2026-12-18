package com.bayer.ai.aidashboard.service;

import org.springframework.stereotype.Service;

@Service
public class SqlValidator {

    public void validate(String sql) {

        if (sql == null || sql.isBlank()) {
            throw new RuntimeException("Generated SQL is empty");
        }

        String lower = sql.toLowerCase();

        if (lower.contains("delete")
                || lower.contains("update")
                || lower.contains("drop")
                || lower.contains("truncate")
                || lower.contains("alter")) {

            throw new RuntimeException(
                    "Only SELECT queries are allowed");
        }

        if (!lower.trim().startsWith("select")) {

            throw new RuntimeException(
                    "Generated query must be SELECT");
        }
    }
}