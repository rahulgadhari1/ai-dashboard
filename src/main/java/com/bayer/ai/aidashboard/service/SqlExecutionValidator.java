package com.bayer.ai.aidashboard.service;

import com.bayer.ai.aidashboard.adaptive.DatabaseConnectionRegistry;
import com.bayer.ai.aidashboard.adaptive.DialectRegistry;
import com.bayer.ai.aidashboard.model.ValidationResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class SqlExecutionValidator {

    private static final Pattern SCALAR_SUBQUERY_IN_PREDICATE = Pattern.compile(
            "(?is)\\b(?:=|!=|<>|<=|>=|<|>|between)\\s*\\(\\s*select\\b"
    );

    private final JdbcTemplate jdbc;
    private final SqlSafetyService safety;
    private final DatabaseConnectionRegistry connections;
    private final DialectRegistry dialects;

    @Value("${dashboard.adaptive.default-connection:default}")
    private String defaultConnection;

    public ValidationResult validate(String sql) {
        return validate(defaultConnection, sql);
    }

    public ValidationResult validate(String connectionId, String sql) {
        String candidate;
        try {
            candidate = safety.validateAndFix(sql);
        } catch (Exception e) {
            log.warn("SQL safety check failed for connection={}: {}", connectionId, e.getMessage());
            return ValidationResult.failure(e.getMessage());
        }

        if (SCALAR_SUBQUERY_IN_PREDICATE.matcher(candidate).find()) {
            log.warn("SQL planning rejected scalar subquery in predicate for connection={}", connectionId);
            return ValidationResult.failure("Scalar subqueries in comparison/BETWEEN predicates are not allowed; use explicit CTE joins");
        }

        try (Connection c = connections.get(connectionId).getConnection()) {
            boolean original = c.isReadOnly();
            try {
                c.setReadOnly(true);
                String product = c.getMetaData().getDatabaseProductName();
                dialects.require(product).plan(c, candidate);
                log.debug("SQL planning succeeded for connection={}, dialect={}", connectionId, product);
                return ValidationResult.success();
            } finally {
                try {
                    c.setReadOnly(original);
                } catch (SQLException ignored) {
                }
            }
        } catch (SQLException e) {
            log.warn("SQL planning failed for connection={} [SQLSTATE={}]: {}", connectionId, e.getSQLState(), e.getMessage());
            return ValidationResult.failure("Database planning unavailable or failed [SQLSTATE=" + e.getSQLState() + "]: " + e.getMessage());
        } catch (Exception e) {
            log.warn("SQL planning failed for connection={}: {}", connectionId, e.getMessage());
            return ValidationResult.failure("Database planning unavailable or failed: " + e.getMessage());
        }
    }
}