package com.bayer.ai.aidashboard.service;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.Select;
import org.springframework.stereotype.Service;
import java.util.regex.Pattern;
@Service public class SqlSafetyService {
    public String validateAndFix(String sql) {
        if (sql == null || sql.isBlank()) throw new IllegalArgumentException("Empty SQL");
        String s = sql.trim().replaceFirst(";+\\s*$", "");
        try {
            if (!(CCJSqlParserUtil.parse(s) instanceof Select)) throw new IllegalArgumentException("SELECT only");
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid SELECT: " + e.getMessage(), e);
        }
        if (Pattern.compile("(?i)\\b(insert|update|delete|drop|alter|truncate|create|grant|revoke|merge|copy|call|execute)\\b").matcher(s).find()) throw new IllegalArgumentException("Unsafe SQL operation");
        return s;
    }
    public String enforceLimit(String sql, int limit) {
        if (limit < 1) throw new IllegalArgumentException("Invalid limit");
        return "SELECT * FROM (" + validateAndFix(sql) + ") AS dashboard_limited_result LIMIT " + limit;
    }
    public boolean isReadOnly(String sql) {
        try {
            validateAndFix(sql);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
    public void logSql(String sql) {}
}