package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.datasource.KlineDataSourceConfig;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceManager;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class KlineDataSourceManagerTest {

    @Test
    void checkedInDefaultsUseDirectEastmoneyAndKeepYahooAsBackup() throws Exception {
        assertDirectEastmoneyWithYahooBackup(KlineDataSourceConfig.builtInDefaults(false));
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isRegularFile(root.resolve("config/kline-datasources.yaml"))) {
            root = root.getParent();
        }
        // In isolated Docker builds (.dockerignore excludes runtime config/), built-in defaults are verified above.
        if (root != null) {
            assertDirectEastmoneyWithYahooBackup(
                    KlineDataSourceConfig.loadYamlOrDefault(root.resolve("config/kline-datasources.yaml")));
        }
    }

    private static void assertDirectEastmoneyWithYahooBackup(KlineDataSourceConfig config) {
        assertEquals("eastmoney-direct", config.getActiveSourceId());
        var primary = config.findSource("eastmoney-direct");
        var backup = config.findSource("yahoo-query1");
        assertTrue(primary.isEnabled());
        assertEquals("DIRECT", primary.getProxyPolicy());
        assertTrue(backup.isEnabled());
        assertTrue(backup.getPriority() > primary.getPriority());
        assertTrue(config.isAutoSwitchEnabled());
    }

    @Test
    void sinaUsesSupportedProbeWithoutBecomingGoldPrimary(@TempDir Path tempDir) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requested = new java.util.concurrent.atomic.AtomicReference<String>();
        server.createContext("/", ex -> {
            requested.set(ex.getRequestURI().getRawQuery());
            var now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
            var timestamp = now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            byte[] data = ("[{\"d\":\"" + timestamp + "\",\"o\":\"1.1\",\"h\":\"1.2\",\"l\":\"1.0\",\"c\":\"1.1\"}]")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, data.length);
            try (var out = ex.getResponseBody()) { out.write(data); }
        });
        server.start();
        try {
            var cfg = new KlineDataSourceConfig();
            cfg.setActiveSourceId("offline");
            cfg.setHealthCheckSymbol("XAUUSD");
            cfg.setAutoSwitchEnabled(true);
            cfg.setAutoFailbackEnabled(true);
            cfg.setAutoHealthCheckEnabled(false);
            cfg.setRecoveryThreshold(1);
            cfg.setSources(List.of(
                    KlineDataSourceConfig.SourceEntry.of("offline", "Local archive", "LOCAL_CSV", true, 100,
                            "", "", "", 5, "", Map.of()),
                    KlineDataSourceConfig.SourceEntry.of("sina", "Sina FX", "SINA_FX", true, 1,
                            "http://127.0.0.1:" + server.getAddress().getPort(), "", "", 5, "", Map.of())
            ));
            var file = tempDir.resolve("sources.yaml");
            KlineDataSourceConfig.saveYamlAtomic(file, cfg);
            var manager = new KlineDataSourceManager(file, tempDir);
            var manual = manager.testSource("sina");
            assertEquals("EURUSD", manual.get("probeSymbol"));
            assertEquals(false, manual.get("supportsConfiguredProbeSymbol"));
            assertEquals(true, manual.get("ok"));
            assertTrue(requested.get().contains("symbol=fx_seurusd"));
            var all = manager.checkAllSourcesHealth(true);
            var sina = (Map<?, ?>) ((Map<?, ?>) all.get("probes")).get("sina");
            assertEquals("EURUSD", sina.get("probeSymbol"));
            assertEquals(true, sina.get("ok"));
            assertEquals("offline", manager.getActiveSourceId());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void crudManualSwitchHealthCheckAndAutoSwitchWorkDeterministically(@TempDir Path tempDir) throws Exception {
        AtomicBoolean primaryUp = new AtomicBoolean(true);
        AtomicBoolean backupUp = new AtomicBoolean(true);

        HttpServer mockHttp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        int port = mockHttp.getAddress().getPort();

        mockHttp.createContext("/primary", ex -> {
            if (!primaryUp.get()) {
                byte[] err = "{\"error\":\"upstream down\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(503, err.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
            byte[] ok = buildMockBarsJson(2650.0, 20).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });

        mockHttp.createContext("/backup", ex -> {
            if (!backupUp.get()) {
                byte[] err = "{\"error\":\"backup down\"}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(500, err.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(err); }
                return;
            }
            byte[] ok = buildMockBarsJson(2652.5, 20).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(ok); }
        });

        mockHttp.start();
        try {
            Path cfgPath = tempDir.resolve("kline-datasources.yaml");
            Path tickDir = Files.createDirectories(tempDir.resolve("ticks"));
            Path warmupDir = Files.createDirectories(tempDir.resolve("warmup"));

            KlineDataSourceConfig initial = new KlineDataSourceConfig();
            initial.setActiveSourceId("mock-primary");
            initial.setAutoSwitchEnabled(false); // Start OFF to verify switch guard first
            initial.setAutoHealthCheckEnabled(false);
            initial.setHealthCheckIntervalSec(30);
            initial.setFailureThreshold(2);
            initial.setHealthCheckSymbol("XAUUSD");
            initial.setSources(List.of(
                    KlineDataSourceConfig.SourceEntry.of("mock-primary", "Mock Primary", "CUSTOM_HTTP", true, 1,
                            "http://127.0.0.1:" + port + "/primary", "", "", 5, "primary", Map.of()),
                    KlineDataSourceConfig.SourceEntry.of("mock-backup", "Mock Backup", "CUSTOM_HTTP", true, 2,
                            "http://127.0.0.1:" + port + "/backup", "", "", 5, "backup", Map.of())
            ));
            KlineDataSourceConfig.saveYamlAtomic(cfgPath, initial);

            KlineDataSourceManager mgr = new KlineDataSourceManager(cfgPath, tickDir);
            assertEquals("mock-primary", mgr.getActiveSourceId());
            assertFalse(mgr.isAutoSwitchEnabled());

            // 1. Both healthy on initial probe
            Map<String, Object> hc1 = mgr.checkAllSourcesHealth(true);
            assertEquals(2L, ((Number) hc1.get("healthyCount")).longValue());
            assertEquals(false, hc1.get("autoSwitched"));

            // 2. Primary goes down while autoSwitchEnabled == false -> must NOT switch
            primaryUp.set(false);
            mgr.checkAllSourcesHealth(true);
            Map<String, Object> hcFail2 = mgr.checkAllSourcesHealth(true);
            assertEquals(false, hcFail2.get("autoSwitched"));
            assertEquals("mock-primary", mgr.getActiveSourceId(), "Must not auto-switch when toggle is OFF");

            // 3. Turn ON autoSwitchEnabled -> next health check must auto-switch to mock-backup
            mgr.setAutoSwitchEnabled(true);
            assertTrue(mgr.isAutoSwitchEnabled());
            Map<String, Object> hcAuto = mgr.checkAllSourcesHealth(true);
            assertEquals(true, hcAuto.get("autoSwitched"));
            assertEquals("mock-backup", mgr.getActiveSourceId());

            // 4. Verify persistence across reload
            KlineDataSourceConfig reloaded = KlineDataSourceConfig.loadYamlOrDefault(cfgPath);
            assertEquals("mock-backup", reloaded.getActiveSourceId());
            assertTrue(reloaded.isAutoSwitchEnabled());

            // 5. Manual real-time switch back to primary (after primary recovers)
            primaryUp.set(true);
            Map<String, Object> sw = mgr.switchActiveSource("mock-primary", "MANUAL", "Primary recovered");
            assertEquals(true, sw.get("switched"));
            assertEquals("mock-primary", mgr.getActiveSourceId());

            // 6. Runtime sync failover: primary fails during syncSymbols() -> automatically fails over to backup & writes CSV
            primaryUp.set(false);
            Map<String, Object> syncRes = mgr.syncSymbols(List.of("XAUUSD"), tickDir, warmupDir, 120, 0, null);
            assertEquals(true, syncRes.get("failoverOccurred"));
            assertEquals("mock-primary", syncRes.get("switchedFrom"));
            assertEquals("mock-backup", syncRes.get("switchedTo"));
            assertEquals("mock-backup", mgr.getActiveSourceId());
            assertTrue(Files.exists(tickDir.resolve("XAUUSD.csv")), "MT5 tick CSV must be written atomically");
            assertTrue(Files.size(tickDir.resolve("XAUUSD.csv")) > 100);

            // 7. CRUD: add a 3rd source, verify apiKey preservation on edit, then delete
            mgr.upsertSource(KlineDataSourceConfig.SourceEntry.of(
                    "custom-extra", "Extra Source", "CUSTOM_HTTP", false, 10,
                    "http://127.0.0.1:" + port + "/backup", "secret-token-9999", "", 8, "extra", Map.of()), false);
            assertNotNull(mgr.getConfigSnapshot().findSource("custom-extra"));

            // Updating with blank apiKey must preserve existing key
            mgr.upsertSource(KlineDataSourceConfig.SourceEntry.of(
                    "custom-extra", "Extra Source Updated", "CUSTOM_HTTP", false, 10,
                    "http://127.0.0.1:" + port + "/backup", "", "", 8, "updated", Map.of()), false);
            assertEquals("secret-token-9999", mgr.getConfigSnapshot().findSource("custom-extra").getApiKey());

            // Cannot delete active source
            assertThrows(IllegalArgumentException.class, () -> mgr.deleteSource("mock-backup"));

            // Can delete non-active source
            mgr.deleteSource("custom-extra");
            assertNull(mgr.getConfigSnapshot().findSource("custom-extra"));
        } finally {
            mockHttp.stop(0);
        }
    }

    @Test
    void autoFailoverToLocalCsvDoesNotOverwritePersistedLivePrimary(@TempDir Path tempDir) throws Exception {
        Path cfgPath = tempDir.resolve("kline-datasources.yaml");
        Path tickDir = Files.createDirectories(tempDir.resolve("ticks"));
        Files.writeString(tickDir.resolve("XAUUSD.csv"),
                "<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n2026.12.01\t00:00:00.000\t2650.00\t2650.20\t\t1\n");

        KlineDataSourceConfig initial = new KlineDataSourceConfig();
        initial.setActiveSourceId("live-primary");
        initial.setAutoSwitchEnabled(true);
        initial.setAutoFailbackEnabled(true);
        initial.setAutoHealthCheckEnabled(false);
        initial.setFailureThreshold(1);
        initial.setHealthCheckSymbol("XAUUSD");
        initial.setSources(List.of(
                KlineDataSourceConfig.SourceEntry.of("live-primary", "Live Primary", "CUSTOM_HTTP", true, 1,
                        "http://127.0.0.1:1/unreachable", "", "", 2, "DIRECT", "primary", Map.of()),
                KlineDataSourceConfig.SourceEntry.of("local-csv", "Local CSV", "LOCAL_CSV", true, 99,
                        "", "", "", 5, "DIRECT", "offline", Map.of())
        ));
        KlineDataSourceConfig.saveYamlAtomic(cfgPath, initial);

        KlineDataSourceManager mgr = new KlineDataSourceManager(cfgPath, tickDir);
        Map<String, Object> hc = mgr.checkAllSourcesHealth(true);
        assertEquals(true, hc.get("autoSwitched"));
        assertEquals("local-csv", mgr.getActiveSourceId(), "Runtime must fail over to local-csv");

        KlineDataSourceConfig onDisk = KlineDataSourceConfig.loadYamlOrDefault(cfgPath);
        assertEquals("live-primary", onDisk.getActiveSourceId(),
                "Transient automatic fallback to LOCAL_CSV must not overwrite persisted live primary on disk");

        // Explicit manual switch to local-csv must still persist
        mgr.switchActiveSource("live-primary", "MANUAL", "restore");
        mgr.switchActiveSource("local-csv", "MANUAL", "explicit offline mode");
        assertEquals("local-csv", KlineDataSourceConfig.loadYamlOrDefault(cfgPath).getActiveSourceId());
    }

    private static String buildMockBarsJson(double basePrice, int count) {
        long nowSec = (Instant.now().getEpochSecond() / 60L) * 60L - (long) count * 60L;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            long t = nowSec + i * 60L;
            double o = basePrice + i * 0.1;
            double c = o + 0.08;
            double h = c + 0.15;
            double l = o - 0.12;
            sb.append("{\"openSec\":").append(t)
                    .append(",\"open\":").append(o)
                    .append(",\"high\":").append(h)
                    .append(",\"low\":").append(l)
                    .append(",\"close\":").append(c)
                    .append(",\"volume\":150}");
        }
        sb.append(']');
        return sb.toString();
    }
}
