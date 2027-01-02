package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.ChartNotesService;
import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Optional PostgreSQL 16 integration test covering Flyway V1..V14 migrations
 * and Phase 4 durable persistence services (UI prefs, chart drawings, chart notes,
 * closed bars, calendar events, macro snapshots, datasource health logs, alerts).
 */
class Phase4PersistencePgIT {

    private static JdbcClient jdbc;
    private static ObjectProvider<JdbcClient> jdbcProvider;
    private static ObjectProvider<TransactionOperations> txProvider;

    static class V1__CoreSchema extends BaseJavaMigration {
        @Override
        public void migrate(Context context) {
            ScriptUtils.executeSqlScript(context.getConnection(), new ClassPathResource("db/schema.sql"));
        }
    }

    @SuppressWarnings("unchecked")
    @BeforeAll
    static void initPgIfAvailable() {
        String url = System.getProperty("ALPHARSIX_PG_TEST_URL", System.getenv("ALPHARSIX_PG_TEST_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "Skipping Phase4PersistencePgIT: ALPHARSIX_PG_TEST_URL is not configured");
        String user = System.getProperty("ALPHARSIX_PG_TEST_USER",
                System.getenv().getOrDefault("ALPHARSIX_PG_TEST_USER", "postgres"));
        String pass = System.getProperty("ALPHARSIX_PG_TEST_PASS",
                System.getenv().getOrDefault("ALPHARSIX_PG_TEST_PASS", "postgres"));

        DriverManagerDataSource ds = new DriverManagerDataSource(url, user, pass);
        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion(MigrationVersion.fromVersion("0"))
                .javaMigrations(new V1__CoreSchema())
                .load()
                .migrate();

        jdbc = JdbcClient.create(ds);
        TransactionTemplate txTemplate = new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbcProvider = mock(ObjectProvider.class);
        when(jdbcProvider.getIfAvailable()).thenReturn(jdbc);
        txProvider = mock(ObjectProvider.class);
        when(txProvider.getIfAvailable()).thenReturn(txTemplate);
    }

    @Test
    void persistsUiPreferencesToPostgresAndSurvivesMissingYaml(@TempDir Path tempDir) throws Exception {
        Path configDir = tempDir.resolve("config");
        Path outputDir = tempDir.resolve("output");
        Files.createDirectories(configDir);
        Files.createDirectories(outputDir);
        AlpharsixServerProperties props = new AlpharsixServerProperties();
        props.setEngineConfigPath(configDir.resolve("alpharsix-engine-default.yaml").toString());
        props.setOutputDir(outputDir.toString());

        UiPreferencesService svc = new UiPreferencesService(props, null, jdbcProvider);
        Map<String, Object> saved = svc.update(Map.of(
                "favoriteMenus", List.of("/chart", "/alpha-rsi"),
                "chartIndicators", Map.of("subMode", "RSI", "candleWindow", 120,
                        "overlays", Map.of("ema", true)),
                "chartPresets", List.of(Map.of(
                        "id", "pg-preset",
                        "name", "PG模板",
                        "prefs", Map.of("subMode", "ATR", "candleWindow", 60,
                                "overlays", Map.of("vpvr", true))))));
        assertEquals("POSTGRESQL", saved.get("storageBackend"));
        assertEquals(true, saved.get("saved"));

        // Delete YAML mirror to prove reads come from PostgreSQL
        Files.deleteIfExists(configDir.resolve("ui-preferences.yaml"));
        Map<String, Object> loaded = svc.read();
        assertEquals("POSTGRESQL", loaded.get("storageBackend"));
        assertEquals(List.of("/chart", "/alpha-rsi"), loaded.get("favoriteMenus"));
        @SuppressWarnings("unchecked")
        Map<String, Object> chart = (Map<String, Object>) loaded.get("chartIndicators");
        assertEquals("RSI", chart.get("subMode"));
        assertEquals(120, chart.get("candleWindow"));

        // Rollback sync: write minimal YAML then call syncAfterConfigRollback
        Files.writeString(configDir.resolve("ui-preferences.yaml"),
                "favoriteMenus:\n  - /matrix\nchartIndicators:\n  subMode: KDJ\n  candleWindow: 240\n");
        svc.syncAfterConfigRollback();
        Files.deleteIfExists(configDir.resolve("ui-preferences.yaml"));
        Map<String, Object> afterRollback = svc.read();
        assertEquals(List.of("/matrix"), afterRollback.get("favoriteMenus"));
        @SuppressWarnings("unchecked")
        Map<String, Object> rbChart = (Map<String, Object>) afterRollback.get("chartIndicators");
        assertEquals("KDJ", rbChart.get("subMode"));
        assertEquals(240, rbChart.get("candleWindow"));
    }

    @Test
    void persistsChartDrawingsAndEnforcesValidation(@TempDir Path tempDir) throws Exception {
        Path outputDir = tempDir.resolve("output");
        Files.createDirectories(outputDir);
        AlpharsixServerProperties props = new AlpharsixServerProperties();
        props.setOutputDir(outputDir.toString());

        ChartDrawingsService svc = new ChartDrawingsService(props, jdbcProvider);
        String sym = "XAUUSD.pg" + UUID.randomUUID().toString().substring(0, 6);
        long t1 = 1_700_000_000_000L;
        long t2 = t1 + 60_000L;

        Map<String, Object> saved = svc.saveDrawings(Map.of(
                "symbol", sym,
                "timeframe", "H1",
                "drawings", List.of(
                        Map.of("id", "trend-1", "kind", "trend",
                                "from", Map.of("timeMs", t1, "price", 2650.5),
                                "to", Map.of("timeMs", t2, "price", 2660.0)),
                        Map.of("id", "fib-1", "kind", "fib",
                                "from", Map.of("timeMs", t1, "price", 2640.0),
                                "to", Map.of("timeMs", t2, "price", 2680.0),
                                "levels", List.of(0.0, 0.5, 0.618, 1.0)))));
        assertEquals("POSTGRESQL", saved.get("storageBackend"));
        assertEquals(true, saved.get("saved"));

        // Delete JSON mirror to verify PostgreSQL read
        Files.deleteIfExists(outputDir.resolve("chart_drawings.json"));
        Map<String, Object> loaded = svc.getDrawings(sym, "H1");
        assertEquals("POSTGRESQL", loaded.get("storageBackend"));
        assertEquals(2, ((List<?>) loaded.get("drawings")).size());

        // Validation guards
        assertThrows(BizException.class, () -> svc.getDrawings("bad/sym", "H1"));
        assertThrows(BizException.class, () -> svc.saveDrawings(Map.of(
                "symbol", sym, "timeframe", "H1",
                "drawings", List.of(Map.of("id", "bad-fib", "kind", "fib",
                        "from", Map.of("timeMs", t1, "price", 2650.0),
                        "to", Map.of("timeMs", t2, "price", 2650.0),
                        "levels", List.of(0.5))))));
        assertThrows(BizException.class, () -> svc.saveDrawings(Map.of(
                "symbol", sym, "timeframe", "H1",
                "drawings", List.of(Map.of("id", "bad-lvl", "kind", "fib",
                        "from", Map.of("timeMs", t1, "price", 2640.0),
                        "to", Map.of("timeMs", t2, "price", 2680.0),
                        "levels", List.of(0.333))))));
        List<Map<String, Object>> tooMany = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            tooMany.add(Map.of("id", "t-" + i, "kind", "trend",
                    "from", Map.of("timeMs", t1, "price", 2600.0 + i),
                    "to", Map.of("timeMs", t2, "price", 2601.0 + i)));
        }
        assertThrows(BizException.class, () -> svc.saveDrawings(Map.of(
                "symbol", sym, "timeframe", "H1", "drawings", tooMany)));
    }

    @Test
    void seedsListsAndDeletesChartNotesInPostgres(@TempDir Path tempDir) throws Exception {
        Path outputDir = tempDir.resolve("output");
        Files.createDirectories(outputDir);
        ChartNotesService fileNotes = new ChartNotesService(outputDir);
        ChartNotesService.ChartNote seeded = fileNotes.addNote("XAUUSD", "H1", 1_700_000_000_000L, 2655.0, "复盘", "seed note");

        DurableChartNotesService durable = new DurableChartNotesService(fileNotes, jdbcProvider);
        assertEquals("POSTGRESQL", durable.storageBackend());
        List<ChartNotesService.ChartNote> listed = durable.listNotes("XAUUSD", "H1");
        assertTrue(listed.stream().anyMatch(n -> n.id().equals(seeded.id())));

        ChartNotesService.ChartNote created = durable.addNote("EURUSD", "M15", 1_700_000_100_000L, 1.085, "突破", "pg note");
        assertEquals(1, durable.listNotes("EURUSD", "M15").stream().filter(n -> n.id().equals(created.id())).count());

        assertTrue(durable.deleteNote(created.id()));
        assertTrue(durable.listNotes("EURUSD", "M15").stream().noneMatch(n -> n.id().equals(created.id())));
    }

    @Test
    void persistsMarketBarsCalendarMacroHealthAndAlerts() {
        MarketDataPersistenceService svc = new MarketDataPersistenceService(jdbcProvider, txProvider);
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String sym = "XAU" + suffix.toUpperCase();
        long openMs = 1_700_000_000_000L;

        // 1. Only closed bars persisted
        Bar closedBar = new Bar("PG_TEST", sym, Timeframe.M5, openMs, openMs + 300_000L,
                2650.0, 2655.0, 2648.0, 2653.0, 42, true);
        Bar openBar = new Bar("PG_TEST", sym, Timeframe.M5, openMs + 300_000L, openMs + 600_000L,
                2653.0, 2654.0, 2652.0, 2653.5, 5, false);
        assertEquals(1, svc.persistClosedBars(List.of(closedBar, openBar)));
        long barCount = jdbc.sql("SELECT COUNT(*) FROM t_market_bar WHERE symbol = :s")
                .param("s", sym).query(Long.class).single();
        assertEquals(1L, barCount, "Unclosed bars must not be persisted to t_market_bar");

        // 2. Calendar event upsert & delete
        String evtId = "cal_pg_" + suffix;
        var item = new EconomicCalendarService.CalendarItem(
                evtId, openMs, "2023-11-14T22:13:20Z", "USD", "United States", "HIGH",
                "US CPI", "3.2%", "3.1%", "3.7%", "INFLATION", "BULLISH_MISS", "HIGH", "HOT",
                openMs - 600_000L, openMs + 600_000L, List.of("XAUUSD"), "TEST", "note");
        assertEquals(1, svc.persistCalendarEvents(List.of(item)));
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM t_calendar_event WHERE event_id = :id")
                .param("id", evtId).query(Long.class).single());
        assertTrue(svc.deleteCalendarEvent(evtId));

        // 3. Macro snapshot
        svc.recordMacroSnapshot(Map.of("activeSourceId", "pg_macro_" + suffix, "regimeLabel", "RISK_OFF", "stale", false));
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM t_macro_factor_snapshot WHERE source_id = :s")
                .param("s", "pg_macro_" + suffix).query(Long.class).single());

        // 4. Data source health log
        svc.recordDataSourceHealth("KLINE", "pg_src_" + suffix, "TEST", true, 42L, "ok");
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM t_datasource_health_log WHERE source_id = :s")
                .param("s", "pg_src_" + suffix).query(Long.class).single());

        // 5. Alert event insert & ack update
        String alertId = "alt_pg_" + suffix;
        AlertSignal sig = new AlertSignal(
                alertId, "XAUUSD", Timeframe.M15, openMs, "EMA_CROSS", "TREND", "HIGH",
                MarketDirection.BULLISH, 2653.0, MarketAlpharsix.NORMAL_MOMENTUM, true, "Cross", "Detail");
        assertEquals(1, svc.persistTriggeredAlerts(List.of(sig)));
        svc.updateAlertAckStates(Map.of(alertId,
                new CustomAlertService.AlertLifecycleState(alertId, "ACKNOWLEDGED", "reviewed", openMs + 1000L)));
        String status = jdbc.sql("SELECT ack_status FROM t_alert_event WHERE alert_id = :id")
                .param("id", alertId).query(String.class).single();
        assertEquals("ACKNOWLEDGED", status);
    }

    @Test
    void marketDataPersistenceNoOpsSafelyWithoutDatabase() {
        @SuppressWarnings("unchecked")
        ObjectProvider<JdbcClient> emptyJdbc = mock(ObjectProvider.class);
        when(emptyJdbc.getIfAvailable()).thenReturn(null);
        @SuppressWarnings("unchecked")
        ObjectProvider<TransactionOperations> emptyTx = mock(ObjectProvider.class);
        when(emptyTx.getIfAvailable()).thenReturn(null);

        MarketDataPersistenceService svc = new MarketDataPersistenceService(emptyJdbc, emptyTx);
        assertFalse(svc.isAvailable());
        assertEquals(0, svc.persistClosedBars(List.of()));
        assertEquals(0, svc.persistCalendarEvents(List.of()));
        assertFalse(svc.deleteCalendarEvent("missing"));
        assertDoesNotThrow(() -> svc.recordMacroSnapshot(Map.of("x", 1)));
        assertDoesNotThrow(() -> svc.recordDataSourceHealth("KLINE", "src", "TEST", true, 1L, "ok"));
        assertEquals(0, svc.persistTriggeredAlerts(List.of()));
        assertDoesNotThrow(() -> svc.updateAlertAckStates(Map.of()));
    }
}
