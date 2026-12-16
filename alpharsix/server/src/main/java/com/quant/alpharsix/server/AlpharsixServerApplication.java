package com.quant.alpharsix.server;

import com.quant.alpharsix.server.framework.persistence.WebhookUrlMigration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.health.DataRedisHealthContributorAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.health.DataRedisReactiveHealthContributorAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.cache.annotation.EnableCaching;

import java.util.TimeZone;

/**
 * Spring Boot 4.2.0 Control Plane entrypoint for Market Alpharsix Web.
 * <p>
 * Runs with Java 25 Virtual Threads and zero external DB/Redis requirement by default
 * (optional PostgreSQL persistence and optional Redis hot-state/L2 cache activate cleanly when configured).
 */
@SpringBootApplication(exclude = {
        DataSourceAutoConfiguration.class,
        DataSourceTransactionManagerAutoConfiguration.class,
        JdbcTemplateAutoConfiguration.class,
        DataRedisAutoConfiguration.class,
        DataRedisReactiveAutoConfiguration.class,
        DataRedisRepositoriesAutoConfiguration.class,
        DataRedisHealthContributorAutoConfiguration.class,
        DataRedisReactiveHealthContributorAutoConfiguration.class
})
@EnableCaching
public class AlpharsixServerApplication {

    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains(WebhookUrlMigration.COMMAND)) {
            WebhookUrlMigration.run(args);
            return;
        }
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(AlpharsixServerApplication.class, args);
    }
}
