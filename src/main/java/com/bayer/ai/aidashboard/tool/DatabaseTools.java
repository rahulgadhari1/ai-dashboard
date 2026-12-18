package com.bayer.ai.aidashboard.tool;

import com.bayer.ai.aidashboard.repository.DatabaseRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class DatabaseTools {

    private final JdbcTemplate jdbcTemplate;

    public List<Map<String,Object>>
    executeQuery(String sql) {

        return jdbcTemplate.queryForList(sql);
    }
}