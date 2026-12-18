package com.bayer.ai.aidashboard.adaptive;

import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration(proxyBeanMethods = false)
public class LearningDataSourceConfiguration {
    @Bean("learningJdbcTemplate")
    public JdbcTemplate learningJdbcTemplate(@Qualifier("learningDataSource") DataSource source) {
        return new JdbcTemplate(source);
    }
}
