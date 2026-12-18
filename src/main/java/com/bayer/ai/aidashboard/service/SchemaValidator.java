package com.bayer.ai.aidashboard.service;

import org.springframework.stereotype.Service;

@Service
public class SchemaValidator {

    public boolean validate(String sql) {

        String lower = sql.toLowerCase();

        return lower.contains("from sales");
    }
}