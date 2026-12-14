package com.quant.alpharsix.server.framework.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** One bounded database transaction per batch. No external side effects or live credentials. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "alpharsix.research", name = "enabled", havingValue = "true")
@EnableScheduling
class ResearchProjection {
    private final JdbcClient db;

    ResearchProjection(JdbcClient db) {
        this.db = db;
    }

    @Scheduled(fixedDelayString = "${alpharsix.research.projection-delay-ms:3000}")
    void project() {
        db.sql("select ah.project_events()").query(Integer.class).single();
    }
}
