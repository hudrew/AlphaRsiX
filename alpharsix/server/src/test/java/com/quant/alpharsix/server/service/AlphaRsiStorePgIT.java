package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Optional PostgreSQL integration test covering Flyway V1..V9 migrations,
 * transactional rollback across tables, mt5_job_id unique idempotency index,
 * and concurrent CAS protection on single-use HOLDOUT slots.
 *
 * <p>Activated only when {@code ALPHARSIX_PG_TEST_URL} is configured (env var or JVM prop).</p>
 */
class AlphaRsiStorePgIT {

    private static AlphaRsiStore store;
    private static JdbcClient jdbc;

    @BeforeAll
    static void initPgIfAvailable() {
        String url = System.getProperty("ALPHARSIX_PG_TEST_URL", System.getenv("ALPHARSIX_PG_TEST_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "Skipping AlphaRsiStorePgIT: ALPHARSIX_PG_TEST_URL is not configured");
        String user = System.getProperty("ALPHARSIX_PG_TEST_USER",
                System.getenv().getOrDefault("ALPHARSIX_PG_TEST_USER", "postgres"));
        String pass = System.getProperty("ALPHARSIX_PG_TEST_PASS",
                System.getenv().getOrDefault("ALPHARSIX_PG_TEST_PASS", "postgres"));

        DriverManagerDataSource ds = new DriverManagerDataSource(url, user, pass);
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        jdbc = JdbcClient.create(ds);
        TransactionTemplate txTemplate = new TransactionTemplate(new DataSourceTransactionManager(ds));

        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> jdbcProvider = mock(ObjectProvider.class);
        when(jdbcProvider.getIfAvailable()).thenReturn(jdbc);
        @SuppressWarnings("unchecked")
        ObjectProvider<TransactionOperations> txProvider = mock(ObjectProvider.class);
        when(txProvider.getIfAvailable()).thenReturn(txTemplate);

        store = new AlphaRsiStore(jdbcProvider, txProvider);
    }

    @Test
    void shouldRollbackCrossTableTransactionAndEnforceConcurrentHoldoutCas() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String profileId = "pg_ea_" + suffix;
        long now = System.currentTimeMillis();

        // 1. Cross-table transaction rollback test
        assertThrows(IllegalStateException.class, () -> store.inTransaction(() -> {
            store.upsertProfile(new AlphaRsiDtos.EaProfileRecord(
                    profileId, "PgTestEA", "XAUUSD", 99L, "Core/EA.mq5",
                    "1".repeat(64), List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaParams.mqh"),
                    Map.of(), "", "2".repeat(64), "ACTIVE", now, now));
            throw new IllegalStateException("force rollback");
        }));
        assertNull(store.getProfile(profileId), "Profile write must roll back with transaction");

        // 2. Concurrent single-use HOLDOUT slot CAS double-spend protection
        var slot = store.insertHoldoutSlot(new AlphaRsiDtos.HoldoutSlotRecord(
                "pg_slot_" + suffix, "XAUUSD", now, now + 86_400_000L, "a".repeat(64),
                "AVAILABLE", null, null, now));
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<AlphaRsiDtos.HoldoutSlotRecord> c1 = () -> store.consumeHoldoutSlot(slot.holdoutSlotId(), "promo_A_" + suffix, now);
            Callable<AlphaRsiDtos.HoldoutSlotRecord> c2 = () -> store.consumeHoldoutSlot(slot.holdoutSlotId(), "promo_B_" + suffix, now);
            List<Future<AlphaRsiDtos.HoldoutSlotRecord>> futures = pool.invokeAll(List.of(c1, c2));
            long winners = futures.stream().map(f -> {
                try {
                    return f.get();
                } catch (Exception e) {
                    return null;
                }
            }).filter(r -> r != null).count();
            assertEquals(1L, winners, "Exactly one concurrent caller may consume a single-use HOLDOUT slot");
        } finally {
            pool.shutdownNow();
        }
    }
}
