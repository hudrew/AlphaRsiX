package com.quant.alpharsix.server.framework.config;

import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.server.framework.cache.RedisHotStateStore;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Optional Redis hot-state &amp; L2 cache wiring for {@code alpharsix-server}.
 *
 * <p>Disabled by default ({@code alpharsix.server.redis.enabled=false}) so the control plane runs
 * cleanly with zero external Redis requirement; activates seamlessly when enabled via
 * {@code ALPHARSIX_REDIS_ENABLED=true}.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class RedisConfig {

    @Bean
    @ConfigurationProperties(prefix = "alpharsix.server.redis")
    RedisProperties redisProperties() {
        return new RedisProperties();
    }

    @Bean
    @ConditionalOnProperty(prefix = "alpharsix.server.redis", name = "enabled", havingValue = "true")
    LettuceConnectionFactory redisConnectionFactory(RedisProperties props) {
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(props.getHost(), props.getPort());
        standalone.setDatabase(props.getDatabase());
        if (props.getPassword() != null && !props.getPassword().isBlank()) {
            standalone.setPassword(RedisPassword.of(props.getPassword()));
        }
        Duration timeout = Duration.ofMillis(Math.max(200L, props.getTimeoutMs()));
        LettuceClientConfiguration.LettuceClientConfigurationBuilder builder = LettuceClientConfiguration.builder()
                .commandTimeout(timeout)
                .shutdownTimeout(Duration.ofMillis(500));
        if (props.isSsl()) {
            builder.useSsl();
        }
        LettuceConnectionFactory factory = new LettuceConnectionFactory(standalone, builder.build());
        factory.setValidateConnection(false);
        factory.setShareNativeConnection(true);
        return factory;
    }

    @Bean
    @ConditionalOnProperty(prefix = "alpharsix.server.redis", name = "enabled", havingValue = "true")
    StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    @Bean
    @ConditionalOnProperty(prefix = "alpharsix.server.redis", name = "enabled", havingValue = "true")
    RedisHotStateStore redisHotStateStore(StringRedisTemplate template, RedisProperties props) {
        RedisHotStateStore store = new RedisHotStateStore(
                template, props.getKeyPrefix(), props.getHost(), props.getPort(), props.getDatabase());
        long pingMs = store.pingLatencyMs();
        if (pingMs >= 0) {
            log.info("Redis HotStateStore enabled and connected ({}:{}, db={}, prefix={}, ping={}ms)",
                    props.getHost(), props.getPort(), props.getDatabase(), store.keyPrefix(), pingMs);
        } else {
            log.warn("Redis HotStateStore enabled ({}:{}, db={}) but currently unreachable; local fallback active",
                    props.getHost(), props.getPort(), props.getDatabase());
        }
        return store;
    }

    @Bean
    @ConditionalOnMissingBean(HotStateStore.class)
    HotStateStore noopHotStateStore() {
        return HotStateStore.noop();
    }

    @Data
    public static class RedisProperties {
        private boolean enabled = false;
        private String host = "127.0.0.1";
        private int port = 6379;
        private String password = "";
        private int database = 0;
        private String keyPrefix = "alpharsix:";
        private long timeoutMs = 1500L;
        private boolean ssl = false;
    }
}
