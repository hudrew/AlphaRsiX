package com.quant.alpharsix.server.framework.config;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "alpharsix.server.database", name = "enabled", havingValue = "true")
class PostgresConfig {

    @Bean
    @ConfigurationProperties("alpharsix.server.database")
    DatabaseProperties databaseProperties() {
        return new DatabaseProperties();
    }

    @Bean(destroyMethod = "close")
    HikariDataSource dataSource(DatabaseProperties properties) {
        if (properties.getUrl() == null || !properties.getUrl().startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("ALPHARSIX_DB_URL must be a PostgreSQL JDBC URL");
        }
        var source = new HikariDataSource();
        source.setJdbcUrl(properties.getUrl());
        source.setUsername(properties.getUsername());
        source.setPassword(properties.getPassword());
        source.setMaximumPoolSize(4);
        source.setConnectionTimeout(3_000);
        return source;
    }

    @Bean(initMethod = "migrate")
    Flyway flyway(HikariDataSource dataSource,
            @org.springframework.beans.factory.annotation.Value("${alpharsix.research.enabled:false}") boolean research) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(research ? "classpath:research" : "classpath:db/migration")
                .baselineOnMigrate(!research)
                .baselineVersion(MigrationVersion.fromVersion("0"))
                .javaMigrations(new V1__CoreSchema())
                .load();
    }

    @Bean
    JdbcClient jdbcClient(HikariDataSource dataSource, Flyway flyway) {
        return JdbcClient.create(dataSource);
    }

    @Bean
    TransactionOperations jdbcTransactionOperations(HikariDataSource dataSource, Flyway flyway) {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @lombok.Getter
    @lombok.Setter
    static class DatabaseProperties {
        private String url;
        private String username;
        private String password;
    }

    static class V1__CoreSchema extends BaseJavaMigration {
        @Override
        public void migrate(Context context) {
            ScriptUtils.executeSqlScript(context.getConnection(), new ClassPathResource("db/schema.sql"));
        }
    }
}
