package com.bayer.ai.aidashboard.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class PromptSchemaService {

    private final JdbcTemplate jdbcTemplate;

    public String buildSchemaPrompt() {

        StringBuilder sb = new StringBuilder();

        sb.append("""
                Database Table: sales

                Available Columns:
                """);

        List<Map<String, Object>> columns =
                jdbcTemplate.queryForList("""
                        SELECT column_name, data_type
                        FROM information_schema.columns
                        WHERE table_name = 'sales'
                        ORDER BY ordinal_position
                        """);

        for (Map<String, Object> row : columns) {

            sb.append(row.get("column_name"))
                    .append(" (")
                    .append(row.get("data_type"))
                    .append(")")
                    .append("\n");
        }

        appendDistinctValues(sb, "product");
        appendDistinctValues(sb, "region");

        sb.append("""

                SQL Rules:

                1. Use PostgreSQL syntax.
                2. Generate SELECT queries only.
                3. Never generate UPDATE, DELETE, INSERT, DROP, ALTER, or TRUNCATE.
                4. If user mentions a product value,
                   filter using the product column.
                5. If user mentions a region value,
                   filter using the region column.
                6. cheapest / minimum / lowest
                   => ORDER BY amount ASC LIMIT 1
                7. highest / top / maximum
                   => ORDER BY amount DESC LIMIT 1
                8. Return SQL only.
                9. Do not return explanations.
                10. Do not return markdown.
                11. Do not return HTML.
                12. Do not return code fences.
                """);

        return sb.toString();
    }

    private void appendDistinctValues(
            StringBuilder sb,
            String column) {

        try {

            List<String> values =
                    jdbcTemplate.queryForList(
                            "SELECT DISTINCT " + column +
                                    " FROM sales WHERE " + column + " IS NOT NULL",
                            String.class);

            sb.append("\n")
                    .append(column)
                    .append(" values: ")
                    .append(values)
                    .append("\n");

        } catch (Exception ex) {

            System.err.println(
                    "Failed to load distinct values for column: " + column);

            ex.printStackTrace();
        }
    }
}