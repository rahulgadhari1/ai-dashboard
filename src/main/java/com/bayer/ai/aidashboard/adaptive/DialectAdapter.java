package com.bayer.ai.aidashboard.adaptive;

import java.sql.Connection;
import java.sql.SQLException;

public interface DialectAdapter {
    boolean supports(String productName);
    /** Must validate without executing user SQL; fail closed if unsupported. */
    void plan(Connection connection, String sql) throws SQLException;
}
