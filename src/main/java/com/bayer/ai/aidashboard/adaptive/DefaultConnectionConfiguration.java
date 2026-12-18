package com.bayer.ai.aidashboard.adaptive;

import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Safe development default. Configure separate beans for production isolation. */
@Configuration
public class DefaultConnectionConfiguration {
    @Bean("learningDataSource")
    @ConditionalOnProperty(name="dashboard.adaptive.use-primary-learning-store", havingValue="true")
    public DataSource learningDataSource(DataSource primary) { return primary; }

    @Bean
    public DefaultConnectionRegistration defaultConnectionRegistration(
            DatabaseConnectionRegistry registry, DataSource primary,
            @Value("${dashboard.adaptive.default-connection:default}") String id) {
        return new DefaultConnectionRegistration(registry, primary, id);
    }
    public static class DefaultConnectionRegistration {
        public DefaultConnectionRegistration(DatabaseConnectionRegistry registry, DataSource primary, String id) {
            registry.register(id, primary);
        }
    }
}
