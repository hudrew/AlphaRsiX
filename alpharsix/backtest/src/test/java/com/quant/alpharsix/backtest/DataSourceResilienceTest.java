package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.datasource.KlineBar;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceAdapters;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceConfig;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceManager;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.datasource.OutboundHttpClientFactory;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.StrategyBias;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive offline verification for:
 *  - Auto-Failback with recovery hysteresis (recovering from local-csv / backup to primary)
 *  - Market-data Staleness Guard + MT5 AUTO_ALPHARSIX PAUSE_NEW shield
 *  - Per-symbol partial fallback
 *  - Domestic direct-access adapters (EASTMONEY K-line/Macro + SINA_FX K-line)
 *  - Local MT5 read-only K-line & native calendar ingest (MT5_LOCAL)
 *  - Multi-proxy pool automatic failover & per-source DIRECT bypass
 */
class DataSourceResilienceTest {

    @Test
    void autoFailbackStalenessAndPerSymbolFallbackWorkDeterministically(@TempDir Path tempDir) throws Exception {
        AtomicBoolean primaryUp = new AtomicBoolean(true);
        AtomicBoolean primaryStale = new AtomicBoolean(false);
        AtomicBoolean primaryRejectEur = new AtomicBoolean(false);
        AtomicBoolean primaryStaleEur = new AtomicBoolean(false);
        AtomicBoolean backupStale = new AtomicBoolean(false);

        HttpServer mockHttp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        int port = mockHttp.getAddress().getPort();

        mockHttp.createContext("/primary", ex -> {
            String query = ex.getRequestURI().getRawQuery() == null ? "" : ex.getRequestURI().getRawQuery();
            if (!primaryUp.get() || (primaryRejectEur.get() && query.contains("EURUSD"))) {
                byte[] err = "{\"error\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(503, err.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
            long ageOffsetSec = !query.contains("interval=1m") ? 300_000L : primaryStale.get() || (primaryStaleEur.get() && query.contains("EURUSD")) ? 1800L : 60L; // 30min old when stale, 1min old when fresh
            byte[] ok = buildMockBarsJson(2650.0, 20, ageOffsetSec).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });

        mockHttp.createContext("/backup", ex -> {
            if (!ex.getRequestURI().getRawQuery().contains("interval=1m")) {
                ex.sendResponseHeaders(503, -1);
                ex.close();
                return;
            }
            byte[] ok = buildMockBarsJson(1.0820, 20, backupStale.get() ? 1800L : 60L).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });

        mockHttp.start();
        try {
            Path cfgPath = tempDir.resolve("kline-datasources.yaml");
            Path tickDir = Files.createDirectories(tempDir.resolve("ticks"));
            Path warmupDir = Files.createDirectories(tempDir.resolve("warmup"));
            Files.writeString(tickDir.resolve("XAUUSD.csv"), "<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n2026.01.01\t00:00:00.000\t2650.00\t2650.20\t\t1\n");

            KlineDataSourceConfig cfg = new KlineDataSourceConfig();
            cfg.setActiveSourceId("local-csv"); // Simulate starting stuck on static local-csv
            cfg.setAutoSwitchEnabled(true);
            cfg.setAutoFailbackEnabled(true);
            cfg.setAutoHealthCheckEnabled(false);
            cfg.setFailureThreshold(1);
            cfg.setRecoveryThreshold(2); // Recover after 2 consecutive healthy checks
            cfg.setMaxStaleSec(300);
            cfg.setPerSymbolFallbackEnabled(true);
            cfg.setHealthCheckSymbol("XAUUSD");
            cfg.setSources(List.of(
                    KlineDataSourceConfig.SourceEntry.of("live-primary", "Live Primary", "CUSTOM_HTTP", true, 1,
                            "http://127.0.0.1:" + port + "/primary", "", "", 5, "DIRECT", "primary", Map.of()),
                    KlineDataSourceConfig.SourceEntry.of("live-backup", "Live Backup", "CUSTOM_HTTP", true, 2,
                            "http://127.0.0.1:" + port + "/backup", "", "", 5, "DIRECT", "backup", Map.of()),
                    KlineDataSourceConfig.SourceEntry.of("local-csv", "Local CSV", "LOCAL_CSV", true, 99,
                            "", "", "", 5, "DIRECT", "offline", Map.of())
            ));
            KlineDataSourceConfig.saveYamlAtomic(cfgPath, cfg);

            KlineDataSourceManager mgr = new KlineDataSourceManager(cfgPath, tickDir);
            mgr.setForceMarketOpenForTest(true);

            // 1. Auto-Failback from local-csv -> live-primary after recoveryThreshold=2 consecutive healthy probes
            Map<String, Object> hc1 = mgr.checkAllSourcesHealth(true);
            assertEquals("local-csv", mgr.getActiveSourceId(), "Should wait until recoveryThreshold=2 before failback");
            assertEquals(false, hc1.get("autoSwitched"));

            Map<String, Object> hc2 = mgr.checkAllSourcesHealth(true);
            assertEquals(true, hc2.get("autoSwitched"));
            assertEquals("live-primary", mgr.getActiveSourceId(), "Must auto-failback from local-csv to live-primary");

            // 2. Staleness Guard: primary returns HTTP 200 but 30-min stale bars -> fails over to fresh live-backup
            primaryStale.set(true);
            Map<String, Object> hcStale = mgr.checkAllSourcesHealth(true);
            assertEquals(true, hcStale.get("autoSwitched"));
            assertEquals("live-backup", mgr.getActiveSourceId(), "Stale primary must trigger failover to fresh backup");

            // Cache EURUSD higher-timeframe candles from the primary before we break it.
            primaryStale.set(false);
            var seeded = mgr.syncSymbols(List.of("EURUSD"), tickDir, warmupDir, 60, 600, "live-primary");
            var primarySeed = (Map<?, ?>) ((Map<?, ?>) seeded.get("symbols")).get("EURUSD");
            String primaryKey = (String) primarySeed.get("warmupSourceKey");
            assertTrue(Files.isRegularFile(warmupDir.resolve(primaryKey).resolve("EURUSD_H1.csv")));
            // 3. Per-symbol fallback takes the fresh M1 from backup, but its higher-timeframe fetch fails.
            primaryRejectEur.set(true);
            mgr.switchActiveSource("live-primary", "MANUAL", "test per-symbol fallback");
            Map<String, Object> syncRes = mgr.syncSymbols(List.of("XAUUSD", "EURUSD"), tickDir, warmupDir, 60, 0, null);
            assertEquals(2, ((Number) syncRes.get("okCount")).intValue());
            assertEquals(true, syncRes.get("partialFallbackUsed"));
            var backupSeed = (Map<?, ?>) ((Map<?, ?>) syncRes.get("symbols")).get("EURUSD");
            String backupKey = (String) backupSeed.get("warmupSourceKey");
            assertNotEquals(primaryKey, backupKey);
            assertEquals(List.of(), backupSeed.get("warmupFrames"));
            assertFalse(Files.exists(warmupDir.resolve(backupKey).resolve("EURUSD_H1.csv")));
            assertTrue(Files.isRegularFile(warmupDir.resolve(primaryKey).resolve("EURUSD_H1.csv")));
            assertTrue(Files.exists(tickDir.resolve("XAUUSD.csv")));
            assertTrue(Files.exists(tickDir.resolve("EURUSD.csv")));

            // HTTP success with an old EURUSD minute must not write a fresh-looking file.
            primaryRejectEur.set(false);
            primaryStaleEur.set(true);
            Path freshOnly = Files.createDirectory(tempDir.resolve("fresh-only"));
            var strict = mgr.syncSymbols(List.of("XAUUSD", "EURUSD"), freshOnly, warmupDir, 60, 0, "live-primary");
            var strictRows = (Map<?, ?>) strict.get("symbols");
            assertEquals(1, strict.get("okCount"));
            assertEquals("STALE", ((Map<?, ?>) strictRows.get("EURUSD")).get("status"));
            assertFalse(Files.exists(freshOnly.resolve("EURUSD.csv")));

            var recovered = mgr.syncSymbols(List.of("XAUUSD", "EURUSD"), freshOnly, warmupDir, 60, 0, null);
            var rows = (Map<?, ?>) recovered.get("symbols");
            assertEquals("live-primary", ((Map<?, ?>) rows.get("XAUUSD")).get("sourceId"));
            assertEquals("live-backup", ((Map<?, ?>) rows.get("EURUSD")).get("sourceId"));
            assertEquals("LIVE", ((Map<?, ?>) rows.get("EURUSD")).get("status"));
            assertEquals(2, recovered.get("okCount"));
            byte[] lastValid = Files.readAllBytes(freshOnly.resolve("EURUSD.csv"));

            backupStale.set(true);
            var neither = mgr.syncSymbols(List.of("XAUUSD", "EURUSD"), freshOnly, warmupDir, 60, 0, null);
            assertEquals(1, neither.get("okCount"));
            assertArrayEquals(lastValid, Files.readAllBytes(freshOnly.resolve("EURUSD.csv")));

        } finally {
            mockHttp.stop(0);
        }
    }

    @Test
    void eastMoneyAndSinaDomesticAdaptersParseOhlcAndMacroAccurately(@TempDir Path tempDir) throws Exception {
        HttpServer mockHttp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        int port = mockHttp.getAddress().getPort();

        // Mock EastMoney response (fields2=f51(BJT close time), f52(open), f53(close), f54(high), f55(low), f56(vol))
        mockHttp.createContext("/api/qt/stock/kline/get", ex -> {
            String body = """
                    {"rc":0,"data":{"code":"XAU","preKPrice":3700.00,"klines":[
                      "2026-12-11 21:31,3710.00,3712.50,3714.00,3709.20,120",
                      "2026-12-11 21:32,3712.50,3715.80,3716.90,3711.80,240"
                    ]}}
                    """;
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });

        // Mock Sina FX intraday & daily JSONP responses
        mockHttp.createContext("/forex/api/jsonp.php/var/NewForexService.getMinKline", ex -> {
            String body = "/*comment*/\nvar([{\"d\":\"2026-12-11 21:30:00\",\"o\":\"1.0810\",\"l\":\"1.0805\",\"h\":\"1.0820\",\"c\":\"1.0818\"}]);";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        mockHttp.createContext("/forex/api/jsonp.php/var/NewForexService.getDayKline", ex -> {
            String body = "/*comment*/\nvar(\"2026-12-10,1.0889,1.0752,1.0897,1.0761,|2026-12-11,1.0761,1.0750,1.0830,1.0815\");";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });

        mockHttp.start();
        try {
            KlineDataSourceAdapters adapters = new KlineDataSourceAdapters();

            // 1. EastMoney 1m OHLC & BJT->UTC openSec conversion
            KlineDataSourceConfig.SourceEntry emSrc = KlineDataSourceConfig.SourceEntry.of(
                    "em-test", "EastMoney Test", "EASTMONEY", true, 1,
                    "http://127.0.0.1:" + port, "", "", 5, "DIRECT", "", Map.of());
            List<KlineBar> emBars = adapters.require("EASTMONEY").fetchOhlc(emSrc, "XAUUSD", "1m", 10);
            assertEquals(2, emBars.size());
            KlineBar b0 = emBars.get(0);
            assertEquals(3710.00, b0.open(), 1e-6);
            assertEquals(3714.00, b0.high(), 1e-6);
            assertEquals(3709.20, b0.low(), 1e-6);
            assertEquals(3712.50, b0.close(), 1e-6);
            assertEquals(120L, b0.volume());
            long expectedOpenUtc = LocalDateTime.of(2026, 12, 11, 21, 30).atZone(ZoneId.of("Asia/Shanghai")).toEpochSecond();
            assertEquals(expectedOpenUtc, b0.openSec(), "EastMoney 21:31 BJT close time must convert to 13:30 UTC openSec");

            // 2. Sina FX 1m & 1d parsing
            KlineDataSourceConfig.SourceEntry sinaSrc = KlineDataSourceConfig.SourceEntry.of(
                    "sina-test", "Sina Test", "SINA_FX", true, 2,
                    "http://127.0.0.1:" + port, "", "", 5, "DIRECT", "", Map.of());
            List<KlineBar> sinaM1 = adapters.require("SINA_FX").fetchOhlc(sinaSrc, "EURUSD", "1m", 10);
            assertEquals(1, sinaM1.size());
            assertEquals(1.0810, sinaM1.get(0).open(), 1e-6);
            assertEquals(1.0820, sinaM1.get(0).high(), 1e-6);
            assertEquals(1.0805, sinaM1.get(0).low(), 1e-6);
            assertEquals(1.0818, sinaM1.get(0).close(), 1e-6);

            List<KlineBar> sinaD1 = adapters.require("SINA_FX").fetchOhlc(sinaSrc, "EURUSD", "1d", 10);
            assertEquals(2, sinaD1.size());
            assertEquals(1.0897, sinaD1.get(0).high(), 1e-6);
            assertEquals(1.0752, sinaD1.get(0).low(), 1e-6);
            assertEquals(1.0761, sinaD1.get(0).close(), 1e-6);

            // 3. EastMoney MacroFactorService parsing
            ExternalSourcesConfig extCfg = ExternalSourcesConfig.builtInDefaults();
            extCfg.getProxy().setMode("DIRECT");
            ExternalSourcesConfig.MacroSourceEntry emMacro = ExternalSourcesConfig.MacroSourceEntry.of(
                    "em-macro", "EastMoney Macro", "EASTMONEY", true, 1,
                    "http://127.0.0.1:" + port, "", 5, "test", Map.of());
            emMacro.setProxyPolicy("DIRECT");
            extCfg.getMacro().setSources(List.of(emMacro));
            extCfg.getMacro().setActiveSourceId("em-macro");

            MacroFactorService macroSvc = new MacroFactorService(
                    tempDir, new OutboundHttpClientFactory(extCfg.getProxy()), () -> extCfg, null);
            Map<String, Object> ctx = macroSvc.getContext(true);
            assertEquals("em-macro", ctx.get("sourceId"));
            assertFalse(Boolean.TRUE.equals(ctx.get("stale")));
        } finally {
            mockHttp.stop(0);
        }
    }

    @Test
    void mt5UsesMappedAliasForCandlesAndSpreadAndMarksConfiguredFallback(@TempDir Path dir) throws Exception {
        Path ticks = Files.createDirectory(dir.resolve("ticks"));
        var store = new Mt5LocalQuoteStore(Files.createDirectory(dir.resolve("quote-store")));
        long minute = Instant.now().getEpochSecond() / 60 * 60 - 60;
        var bars = List.of(List.of(minute, 2000.0, 2001.0, 1999.0, 2000.0, 8));
        store.ingest(Map.of("symbols", List.of(
                Map.of("symbol", "XAUUSD", "bid", 2000.0, "ask", 2001.0, "m1", bars),
                Map.of("symbol", "METALX", "bid", 2000.0, "ask", 2000.25, "m1", bars),
                Map.of("symbol", "METALY", "m1", bars))));
        Path cfgFile = dir.resolve("sources.yaml");
        var cfg = new KlineDataSourceConfig();
        cfg.setActiveSourceId("mt5-local");
        cfg.setSources(List.of(KlineDataSourceConfig.SourceEntry.of("mt5-local", "MT5", "MT5_LOCAL",
                true, 1, "", "", "", 5, "DIRECT", "", Map.of("XAUUSD", "METALX", "EURUSD", "METALY"))));
        KlineDataSourceConfig.saveYamlAtomic(cfgFile, cfg);
        var manager = new KlineDataSourceManager(cfgFile, ticks, new KlineDataSourceAdapters(new OutboundHttpClientFactory(), store));
        manager.setForceMarketOpenForTest(true);
        var sync = manager.syncSymbols(List.of("XAUUSD", "EURUSD"), ticks, null, 60, 0, null);
        var results = (Map<?, ?>) sync.get("symbols");
        var gold = (Map<?, ?>) results.get("XAUUSD");
        var euro = (Map<?, ?>) results.get("EURUSD");
        assertEquals(2, sync.get("okCount"));
        assertEquals("MT5_QUOTE", gold.get("spreadSource"));
        assertEquals(.25, (Double) gold.get("spreadPrice"), 1e-9);
        assertEquals("CONFIG_DEFAULT", euro.get("spreadSource"));
        assertTrue((Double) euro.get("spreadPrice") > 0);
    }

    @Test
    void mt5LocalQuoteStoreFeedsKlineAndNativeCalendarAndStaleShieldProtectsAutoAlpharsix(@TempDir Path tempDir) throws Exception {
        Path outDir = Files.createDirectories(tempDir.resolve("output"));
        Path tickDir = Files.createDirectories(tempDir.resolve("ticks"));
        Mt5LocalQuoteStore store = new Mt5LocalQuoteStore(outDir);

        long nowSec = (Instant.now().getEpochSecond() / 60L) * 60L;
        Map<String, Object> payload = Map.of(
                "accountId", "LIVE_10086",
                "server", "Broker-Live01",
                "symbols", List.of(Map.of(
                        "symbol", "XAUUSDm", // Broker suffix must normalize to XAUUSD
                        "bid", 3730.10,
                        "ask", 3730.35,
                        "m1", List.of(
                                List.of(nowSec - 120, 3728.0, 3731.0, 3727.5, 3729.5, 180),
                                List.of(nowSec - 60, 3729.5, 3730.8, 3729.0, 3730.2, 210)
                        ),
                        "h1", List.of(List.of(nowSec - 7200, 3720.0, 3732.0, 3718.0, 3729.5, 4500))
                )),
                "calendarEvents", List.of(Map.of(
                        "eventId", "MT5_NFP_01",
                        "eventUtcMs", System.currentTimeMillis() + 3600_000L,
                        "currency", "USD",
                        "country", "US",
                        "importance", "HIGH",
                        "title", "Non-Farm Payrolls",
                        "forecast", "180K",
                        "previous", "175K"
                ))
        );
        Map<String, Object> ingestRes = store.ingest(payload);
        assertEquals(true, ingestRes.get("ok"));
        assertEquals(3, ((Number) ingestRes.get("barsAccepted")).intValue());
        assertEquals(1, ((Number) ingestRes.get("calendarAccepted")).intValue());

        // Reload store from disk cache to verify atomic persistence
        Mt5LocalQuoteStore reloaded = new Mt5LocalQuoteStore(outDir);
        KlineDataSourceAdapters adapters = new KlineDataSourceAdapters(new OutboundHttpClientFactory(), reloaded);
        KlineDataSourceConfig.SourceEntry mt5Src = KlineDataSourceConfig.SourceEntry.of(
                "mt5-local", "MT5 Local", "MT5_LOCAL", true, 1, "", "", "", 5, "DIRECT", "", Map.of());
        List<KlineBar> m1 = adapters.require("MT5_LOCAL").fetchOhlc(mt5Src, "XAUUSD", "1m", 10);
        assertEquals(2, m1.size());
        assertEquals(3730.2, m1.get(1).close(), 1e-6);

        // Verify MT5_LOCAL native calendar sync
        ExternalSourcesConfig extCfg = ExternalSourcesConfig.builtInDefaults();
        extCfg.getCalendar().setActiveSourceId("mt5-local-calendar");
        EconomicCalendarService calSvc = new EconomicCalendarService(tickDir, 300, 300, new OutboundHttpClientFactory(), reloaded);
        Map<String, Object> calSync = calSvc.syncFromConfiguredSources(InstrumentRegistry.builtInDefaults(), extCfg, false, null);
        assertEquals(true, calSync.get("synced"));
        assertEquals(1, ((Number) calSync.get("fetchedCount")).intValue());

        // Verify MT5 Strategy Control stale-market-data shield degrades AUTO_ALPHARSIX -> PAUSE_NEW
        try (Mt5StrategyControlService mt5Svc = new Mt5StrategyControlService(
                tempDir.resolve("mt5-strategies.yaml"), outDir, null, null)) {
            mt5Svc.updateStrategyMode("xau-trend-1001", "AUTO_ALPHARSIX", "enable auto alpharsix");
            EnumMap<Timeframe, TimeframeAlpharsixState> states = new EnumMap<>(Timeframe.class);
            long nowMs = System.currentTimeMillis();
            states.put(Timeframe.MICRO, new TimeframeAlpharsixState(
                    Timeframe.MICRO, MarketAlpharsix.NORMAL_MOMENTUM, MarketDirection.BULLISH, StrategyBias.TREND_FOLLOWING,
                    0.85, true, true, nowMs, 1.2, 0.7, 0.6, 0.8, 28.0, 38.0, 0.2, "TEST"));
            states.put(Timeframe.H1, new TimeframeAlpharsixState(
                    Timeframe.H1, MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH, StrategyBias.TREND_FOLLOWING,
                    0.88, true, true, nowMs, 1.3, 0.75, 0.65, 0.82, 31.0, 35.0, 0.25, "TEST"));
            var snapshot = new MultiTimeframeSnapshot(
                    "XAUUSD", nowMs, 3730.0, 2.0, false, "", states, 60, 70, 65, 66, "TEST");
            mt5Svc.updateSyncedSnapshots(List.of("XAUUSD"), Map.of("XAUUSD", snapshot), Map.of("XAUUSD", nowMs));

            Mt5StrategyControlService.HeartbeatPayload hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("LIVE_10086");
            hb.setBalance(10000.0);
            hb.setEquity(10000.0);
            Mt5StrategyControlTest.acknowledge(hb, mt5Svc.processHeartbeat(hb));
            Mt5StrategyControlTest.acknowledge(hb, mt5Svc.processHeartbeat(hb));
            mt5Svc.updateGlobalSettings(Map.of("globalMode", "ON"));

            // Fresh market data -> AUTO_ALPHARSIX resolves to ON (code 2)
            Map<String, Object> respFresh = mt5Svc.processHeartbeat(hb);
            @SuppressWarnings("unchecked")
            Map<String, Object> namesFresh = (Map<String, Object>) respFresh.get("effectiveModeNames");
            assertEquals("ON", namesFresh.get("1001"));
            Mt5StrategyControlTest.acknowledge(hb, respFresh);

            // Stale market data -> AUTO_ALPHARSIX must automatically degrade to PAUSE_NEW (code 1)
            mt5Svc.updateMarketDataFreshness(true, 900L, "所有在线源故障");
            Map<String, Object> respStale = mt5Svc.processHeartbeat(hb);
            @SuppressWarnings("unchecked")
            Map<String, Object> namesStale = (Map<String, Object>) respStale.get("effectiveModeNames");
            assertEquals("PAUSE_NEW", namesStale.get("1001"), "Stale market data shield must pause AUTO_ALPHARSIX new trades");
            Mt5StrategyControlTest.acknowledge(hb, respStale);

            // Freshness recovers -> back to ON
            mt5Svc.updateMarketDataFreshness(false, 5L, "恢复");
            Map<String, Object> respRec = mt5Svc.processHeartbeat(hb);
            @SuppressWarnings("unchecked")
            Map<String, Object> namesRec = (Map<String, Object>) respRec.get("effectiveModeNames");
            assertEquals("ON", namesRec.get("1001"));
        }
    }

    @Test
    void outboundProxyPoolFailsOverAndRespectsDirectPolicy() throws Exception {
        AtomicInteger proxy2Hits = new AtomicInteger(0);
        // Simulate a working HTTP proxy on port B (echoing 200 OK for any proxied request)
        HttpServer fakeProxy2 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        int proxy2Port = fakeProxy2.getAddress().getPort();
        fakeProxy2.createContext("/", ex -> {
            proxy2Hits.incrementAndGet();
            byte[] ok = "{\"proxiedBy\":\"proxy2\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });
        fakeProxy2.start();

        // Direct target server on port C
        HttpServer directTarget = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        int directPort = directTarget.getAddress().getPort();
        directTarget.createContext("/direct-ping", ex -> {
            byte[] ok = "{\"direct\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });
        directTarget.start();

        try {
            // Find an unused port for dead proxy #1
            int deadPort;
            try (var ss = new java.net.ServerSocket(0)) {
                deadPort = ss.getLocalPort();
            }

            ExternalSourcesConfig.ProxyConfig pcfg = new ExternalSourcesConfig.ProxyConfig();
            pcfg.setMode("CUSTOM");
            pcfg.setProxyUrl("http://127.0.0.1:" + deadPort);
            pcfg.setProxyPool(List.of("http://127.0.0.1:" + deadPort, "http://127.0.0.1:" + proxy2Port));
            pcfg.setAutoFailoverProxy(true);
            pcfg.setConnectTimeoutSec(2);

            OutboundHttpClientFactory factory = new OutboundHttpClientFactory(pcfg);

            // 1. POLICY_DIRECT must bypass dead proxy completely
            HttpResponse<String> directResp = factory.sendGet(
                    "http://127.0.0.1:" + directPort + "/direct-ping", 5, Map.of(), OutboundHttpClientFactory.POLICY_DIRECT);
            assertEquals(200, directResp.statusCode());
            assertTrue(directResp.body().contains("\"direct\":true"));

            // 2. POLICY_PROXY must fail over from dead proxy #1 to working proxy #2
            HttpResponse<String> proxiedResp = factory.sendGet(
                    "http://example.invalid/test", 5, Map.of(), OutboundHttpClientFactory.POLICY_PROXY);
            assertEquals(200, proxiedResp.statusCode());
            assertTrue(proxiedResp.body().contains("proxy2"));
            assertTrue(proxy2Hits.get() >= 1);
            assertEquals("http://127.0.0.1:" + proxy2Port, factory.getEffectiveProxyUrl());
        } finally {
            fakeProxy2.stop(0);
            directTarget.stop(0);
        }
    }

    private static String buildMockBarsJson(double basePrice, int count, long latestAgeSec) {
        long latestSec = (Instant.now().getEpochSecond() / 60L) * 60L - latestAgeSec;
        long startSec = latestSec - (long) (count - 1) * 60L;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            long t = startSec + i * 60L;
            double o = basePrice + i * 0.05;
            double c = o + 0.03;
            sb.append("{\"openSec\":").append(t)
                    .append(",\"open\":").append(o)
                    .append(",\"high\":").append(c + 0.05)
                    .append(",\"low\":").append(o - 0.05)
                    .append(",\"close\":").append(c)
                    .append(",\"volume\":120}");
        }
        sb.append(']');
        return sb.toString();
    }
}
