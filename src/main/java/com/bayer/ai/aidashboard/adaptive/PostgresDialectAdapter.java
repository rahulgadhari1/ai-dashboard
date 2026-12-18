package com.bayer.ai.aidashboard.adaptive;

import org.springframework.stereotype.Component;
import java.sql.*;
import java.util.Locale;

@Component
public class PostgresDialectAdapter implements DialectAdapter {
    public boolean supports(String name) { return name != null && name.toLowerCase(Locale.ROOT).contains("postgresql"); }
    public void plan(Connection connection, String sql) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("EXPLAIN " + sql)) {
            ps.setQueryTimeout(10);
            try (ResultSet ignored = ps.executeQuery()) { /* plan only */ }
        }
    }
}
