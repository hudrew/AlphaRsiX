package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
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
 * Optional PostgreSQL integration test covering Flyway V1..V13 migrations,
 * transactional rollback across tables, mt5_job_id unique idempotency index,
 * V10 gene-inheritance persistence, V11 durable pending dispatch recovery,
 * V12 immutable strategy version isolation, V13 multi-timeframe/param-subset/dual-mode persistence,
 * and concurrent CAS protection on single-use HOLDOUT slots.
 *
 * <p>Activated only when {@code ALPHARSIX_PG_TEST_URL} is configured (env var or JVM prop).
 * When the URL is unset, Failsafe still discovers this class during {@code verify}, then
 * this fixture skips and prints why. On an empty schema the fixture applies
 * {@code db/schema.sql} (the same V1 baseline as {@code PostgresConfig.V1__CoreSchema})
 * and then runs Flyway from baseline 1, matching the other isolated PostgreSQL tests.</p>
 */
class AlphaRsiStorePgIT {

    private static AlphaRsiStore store;
    private static JdbcClient jdbc;
    private static DriverManagerDataSource adminDs;
    private static String isolatedSchema;

    @BeforeAll
    static void initPgIfAvailable() throws Exception {
        String url = System.getProperty("ALPHARSIX_PG_TEST_URL", System.getenv("ALPHARSIX_PG_TEST_URL"));
        if (url == null || url.isBlank()) {
            String reason = "Skipping AlphaRsiStorePgIT: ALPHARSIX_PG_TEST_URL is not configured. "
                    + "Set the environment variable or JVM property to a PostgreSQL JDBC URL to run this integration test.";
            System.out.println(reason);
            Assumptions.assumeTrue(false, reason);
        }
        String user = System.getProperty("ALPHARSIX_PG_TEST_USER",
                System.getenv().getOrDefault("ALPHARSIX_PG_TEST_USER", "postgres"));
        String pass = System.getProperty("ALPHARSIX_PG_TEST_PASS",
                System.getenv().getOrDefault("ALPHARSIX_PG_TEST_PASS", "postgres"));

        isolatedSchema = "rsi_it_" + UUID.randomUUID().toString().replace("-", "");
        adminDs = new DriverManagerDataSource(url, user, pass);
        try (var conn = adminDs.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA " + isolatedSchema);
        }
        String schemaUrl = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + isolatedSchema;
        DriverManagerDataSource ds = new DriverManagerDataSource(schemaUrl, user, pass);
        try (var conn = ds.getConnection()) {
            ScriptUtils.executeSqlScript(conn, new ClassPathResource("db/schema.sql"));
        }
        Flyway flyway = Flyway.configure()
                .dataSource(ds)
                .defaultSchema(isolatedSchema)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .load();
        flyway.migrate();
        String latest = FlywayMigrationVersions.latestVersion();
        String current = flyway.info().current().getVersion().getVersion();
        if (!latest.equals(current)) {
            throw new IllegalStateException("Flyway current version " + current
                    + " does not match latest migration file version " + latest);
        }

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

    @AfterAll
    static void dropIsolatedSchema() throws Exception {
        if (adminDs == null || isolatedSchema == null) {
            return;
        }
        try (var conn = adminDs.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("DROP SCHEMA IF EXISTS " + isolatedSchema + " CASCADE");
        }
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

        // 2. V10 gene inheritance + V11 durable pending dispatch + V12 immutable strategy version + V13 multi-tf/subset round-trip on real PostgreSQL
        store.upsertProfile(new AlphaRsiDtos.EaProfileRecord(
                profileId, "PgTestEA", "XAUUSD", 99L, "Core/EA.mq5",
                "1".repeat(64), List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaEntryFilter.mqh"),
                Map.of(), "InpMaxSpreadAtrRatio=0.30\n", "2".repeat(64), "ACTIVE", now, now,
                null, List.of("M5", "M15", "H1"), "H1"));
        var savedProfile = store.getProfile(profileId);
        assertEquals(List.of("M5", "M15", "H1"), savedProfile.supportedTimeframes());
        assertEquals("H1", savedProfile.defaultTimeframe());

        String verId = "pg_ver_" + suffix;
        var ver = store.insertStrategyVersionIdempotent(new AlphaRsiDtos.StrategyVersionRecord(
                verId, profileId, 1, null, null, "PgTestEA", "XAUUSD", 99L, "Core/EA.mq5",
                "1".repeat(64), List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaEntryFilter.mqh"),
                Map.of(), "InpMaxSpreadAtrRatio=0.30\n", "2".repeat(64), "3".repeat(64),
                Map.of("schema", "alpha-rsi-strategy-manifest-v1"), "4".repeat(64), "5".repeat(64),
                "PG V12-V13 IT baseline", false, now, List.of("M5", "M15", "H1"), "H1"));
        assertEquals(verId, ver.versionId());
        assertEquals(List.of("M5", "M15", "H1"), ver.supportedTimeframes());
        assertEquals("H1", ver.defaultTimeframe());
        var verDup = store.insertStrategyVersionIdempotent(new AlphaRsiDtos.StrategyVersionRecord(
                "pg_ver_dup_" + suffix, profileId, 2, null, null, "PgTestEA", "XAUUSD", 99L, "Core/EA.mq5",
                "1".repeat(64), List.of("Core/FeatureExtractor.mqh"), List.of("Slots/AlphaEntryFilter.mqh"),
                Map.of(), "InpMaxSpreadAtrRatio=0.30\n", "2".repeat(64), "3".repeat(64),
                Map.of("schema", "alpha-rsi-strategy-manifest-v1"), "4".repeat(64), "5".repeat(64),
                "PG V12 IT duplicate fingerprint", false, now));
        assertEquals(verId, verDup.versionId(), "V12 UNIQUE(profile_id, content_fingerprint) must reuse existing version");
        store.updateProfileActiveVersion(profileId, verId, now);
        assertEquals(verId, store.getProfile(profileId).activeVersionId());

        String campId = "pg_camp_" + suffix;
        store.upsertCampaign(new AlphaRsiDtos.CampaignRecord(
                campId, "PG V10-V13 IT", profileId, null, "XAUUSD", "L2_DSL", "TRAIN_VALID",
                now - 20 * 86_400_000L, now - 10 * 86_400_000L, now - 9 * 86_400_000L, now - 86_400_000L,
                3600, 4, Map.of(), Map.of(), 5, 0, 0, 0L, null, null, "RUNNING", null,
                "pg-it", now, now, "3".repeat(64), null, "job_v11_" + suffix,
                verId, Map.of("versionId", verId, "baseMq5Path", "Core/EA.mq5"),
                "4".repeat(64), "2".repeat(64), "3".repeat(64), "6".repeat(64), false,
                "H1", List.of("InpRsiPeriod", "InpSlAtr"), "Focus H1 high-spread bleed", "GUIDED"));
        var savedCamp = store.getCampaign(campId);
        assertEquals(verId, savedCamp.strategyVersionId());
        assertEquals("H1", savedCamp.timeframe());
        assertEquals(List.of("InpRsiPeriod", "InpSlAtr"), savedCamp.targetParamKeys());
        assertEquals("Focus H1 high-spread bleed", savedCamp.researchPrompt());
        assertEquals("GUIDED", savedCamp.researchMode());

        // V13 diagnosis report dual-mode round-trip + CHECK constraint negative guard
        String diagId = "pg_diag_" + suffix;
        store.saveDiagnosis(new AlphaRsiDtos.DiagnosisRecord(
                diagId, profileId, "XAUUSD", Map.of("timeframe", "H1"), "9".repeat(64), 42,
                "deterministic", "v1", "analyst_v1", Map.of("summary", "ok"), List.of(),
                0, 12L, "pg-it", now, "GUIDED", "Check H1 spread regimes", "H1"));
        var savedDiag = store.getDiagnosis(diagId);
        assertNotNull(savedDiag);
        assertEquals("GUIDED", savedDiag.researchMode());
        assertEquals("Check H1 spread regimes", savedDiag.userPrompt());
        assertEquals("H1", savedDiag.timeframe());

        assertThrows(Exception.class, () -> jdbc.sql(
                "UPDATE t_rsi_campaign SET research_mode = 'INVALID_MODE' WHERE campaign_id = :id")
                .param("id", campId)
                .update(), "V13 CHECK constraint must reject invalid research_mode");

        String jobId = "job_v11_" + suffix;
        store.savePendingDispatch(new AlphaRsiDtos.PendingDispatchRecord(
                jobId, campId, null,
                Map.of("title", "PG durable L2 candidate"),
                "+rule", Map.of("ema_slope_m5_atr", -0.75),
                "// rendered slot mqh", "Slots/AlphaEntryFilter.mqh",
                "4".repeat(64), 120, now));
        var consumed = store.consumePendingDispatch(jobId);
        assertNotNull(consumed, "V11 pending dispatch must survive PostgreSQL persistence");
        assertEquals("PG durable L2 candidate", consumed.hypothesis().get("title"));
        assertEquals(-0.75, ((Number) consumed.mutatedParams().get("ema_slope_m5_atr")).doubleValue(), 1e-6);
        assertEquals("Slots/AlphaEntryFilter.mqh", consumed.slotRelPath());
        assertNull(store.consumePendingDispatch(jobId), "Second consume must return null (one-shot consumption)");

        String trialA = "pg_trl_a_" + suffix;
        String trialB = "pg_trl_b_" + suffix;
        store.appendTrial(new AlphaRsiDtos.TrialRecord(
                trialA, campId, 1, 1, null, consumed.hypothesis(), "L2_DSL",
                consumed.mutationDiffText(), "5".repeat(64), "6".repeat(64),
                true, Map.of("passed", true), "APPROVED", "ok", true, 0, jobId,
                Map.of("expectancy", 0.30), Map.of("expectancy", 0.24), Map.of("pf", 1.35), Map.of("retention", 0.85),
                Map.of("passed", true, "oos_t_stat", 2.8), 1.45, 0.92, "PASSED", null, null,
                consumed.llmTraceSha256(), 120, 15L, now,
                consumed.mutatedParams(), consumed.artifactContent(), consumed.slotRelPath()));
        store.appendTrial(new AlphaRsiDtos.TrialRecord(
                trialB, campId, 2, 2, trialA, consumed.hypothesis(), "L2_DSL",
                consumed.mutationDiffText(), "7".repeat(64), "8".repeat(64),
                true, Map.of("passed", true), "APPROVED", "ok", true, 0, "job_v11_b_" + suffix,
                Map.of("expectancy", 0.31), Map.of("expectancy", 0.25), Map.of("pf", 1.38), Map.of("retention", 0.86),
                Map.of("passed", true, "oos_t_stat", 2.9), 1.48, 0.90, "PASSED", null, null,
                consumed.llmTraceSha256(), 120, 15L, now,
                consumed.mutatedParams(), consumed.artifactContent(), consumed.slotRelPath()));

        var loaded = store.findTrialByMt5JobId(campId, jobId);
        assertNotNull(loaded, "V10 trial must be queryable by mt5_job_id");
        assertEquals("// rendered slot mqh", loaded.artifactContent());
        assertEquals("Slots/AlphaEntryFilter.mqh", loaded.slotRelPath());
        assertEquals(-0.75, ((Number) loaded.mutatedParams().get("ema_slope_m5_atr")).doubleValue(), 1e-6);

        // 3. Concurrent single-use HOLDOUT slot CAS double-spend protection with real FK promotions
        String promoA = "promo_A_" + suffix;
        String promoB = "promo_B_" + suffix;
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                promoA, trialA, profileId, "XAUUSD", "BACKTEST_PASS",
                null, null, Map.of(), null, null, 0, null, "ok", null, null, now, now, null, null));
        store.upsertPromotion(new AlphaRsiDtos.CandidatePromotionRecord(
                promoB, trialB, profileId, "XAUUSD", "BACKTEST_PASS",
                null, null, Map.of(), null, null, 0, null, "ok", null, null, now, now, null, null));

        var slot = store.insertHoldoutSlot(new AlphaRsiDtos.HoldoutSlotRecord(
                "pg_slot_" + suffix, "XAUUSD", now, now + 86_400_000L, "a".repeat(64),
                "AVAILABLE", null, null, now));
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<AlphaRsiDtos.HoldoutSlotRecord> c1 = () -> store.consumeHoldoutSlot(slot.holdoutSlotId(), promoA, now);
            Callable<AlphaRsiDtos.HoldoutSlotRecord> c2 = () -> store.consumeHoldoutSlot(slot.holdoutSlotId(), promoB, now);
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
