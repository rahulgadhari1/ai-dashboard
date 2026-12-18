package com.bayer.ai.aidashboard.adaptive;

import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Dedicated learning database, separate from the business datasource. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "dashboard.adaptive.use-primary-learning-store", havingValue = "false", matchIfMissing = true)
public class LearningStoreDataSourceConfiguration {
    @Bean("learningDataSourceProperties")
    @ConfigurationProperties(prefix = "dashboard.learning.datasource")
    public DataSourceProperties learningDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean("learningDataSource")
    @ConfigurationProperties(prefix = "dashboard.learning.datasource.hikari")
    public DataSource learningDataSource(
            @Qualifier("learningDataSourceProperties") DataSourceProperties properties) {
        if (properties.getUrl() == null || properties.getUrl().isBlank()) {
            throw new IllegalStateException("Missing dashboard.learning.datasource.url for dedicated learning store");
        }
        return properties.initializeDataSourceBuilder()
                .type(com.zaxxer.hikari.HikariDataSource.class)
                .build();
    }
}
