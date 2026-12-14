package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ExternalDataSourceHubTest {

    @Test
    void unifiedHubIsolatesSecretsAndFailsOverMacroCalendarAndNotifiesWebhook(@TempDir Path tempDir) throws Exception {
        CountDownLatch webhookReceived = new CountDownLatch(1);
        AtomicReference<String> lastWebhookBody = new AtomicReference<>("");

        HttpServer mockHttp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        int port = mockHttp.getAddress().getPort();

        // Broken primary macro & calendar endpoints
        mockHttp.createContext("/macro-fail", ex -> {
            byte[] b = "fail".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(503, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        mockHttp.createContext("/macro-ok", ex -> {
            byte[] b = "{\"price\":104.25,\"prevClose\":103.80,\"change1hPct\":0.22}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });

        mockHttp.createContext("/cal-fail", ex -> {
            byte[] b = "err".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        mockHttp.createContext("/cal-ok", ex -> {
            byte[] b = ("[{\"title\":\"US CPI m/m\",\"country\":\"USD\",\"date\":\"2026-12-15T13:30:00Z\","
                    + "\"impact\":\"High\",\"forecast\":\"0.3%\",\"previous\":\"0.2%\"}]").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });

        mockHttp.createContext("/webhook", ex -> {
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastWebhookBody.set(reqBody);
            webhookReceived.countDown();
            byte[] b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });

        mockHttp.start();
        try {
            Path cfgPath = tempDir.resolve("external-sources.yaml");
            Path outDir = Files.createDirectories(tempDir.resolve("output"));
            Path tickDir = Files.createDirectories(tempDir.resolve("ticks"));

            // Seed isolated offline-only config (no external internet calls during unit test)
            ExternalSourcesConfig initCfg = ExternalSourcesConfig.builtInDefaults();
            initCfg.getProxy().setMode("DIRECT");
            initCfg.getProxy().setTestUrl("http://127.0.0.1:" + port + "/macro-ok");
            initCfg.getMacro().setSources(List.of(
                    ExternalSourcesConfig.MacroSourceEntry.of("m-primary", "Macro Primary", "CUSTOM_HTTP", true, 1,
                            "http://127.0.0.1:" + port + "/macro-fail", "", 5, "broken", Map.of()),
                    ExternalSourcesConfig.MacroSourceEntry.of("m-backup", "Macro Backup", "CUSTOM_HTTP", true, 2,
                            "http://127.0.0.1:" + port + "/macro-ok", "", 5, "healthy", Map.of())
            ));
            initCfg.getMacro().setActiveSourceId("m-primary");
            initCfg.getCalendar().setSources(List.of(
                    ExternalSourcesConfig.CalendarSourceEntry.of("c-primary", "Cal Primary", "CUSTOM_JSON", true, 1,
                            List.of("http://127.0.0.1:" + port + "/cal-fail"), "", 5, "broken"),
                    ExternalSourcesConfig.CalendarSourceEntry.of("c-backup", "Cal Backup", "CUSTOM_JSON", true, 2,
                            List.of("http://127.0.0.1:" + port + "/cal-ok"), "", 5, "healthy")
            ));
            initCfg.getCalendar().setActiveSourceId("c-primary");
            ExternalSourcesConfig.saveYamlAtomic(cfgPath, initCfg);

            ExternalDataSourceHub hub = new ExternalDataSourceHub(cfgPath);

            // 1. Proxy connectivity test against local mock
            Map<String, Object> pTest = hub.testProxy(null);
            assertEquals(true, pTest.get("ok"));

            // 2. Configure webhook channel with isolated secret -> verify secret is NOT in main YAML
            ExternalSourcesConfig.WebhookChannelEntry wh = ExternalSourcesConfig.WebhookChannelEntry.of(
                    "ops-hook", "Ops Hook", "GENERIC", true,
                    "http://127.0.0.1:" + port + "/webhook", "", "",
                    true, true, true, "test webhook");
            hub.upsertWebhookChannel(wh, "super-secret-signing-key", false);

            String mainYaml = Files.readString(cfgPath, StandardCharsets.UTF_8);
            assertFalse(mainYaml.contains("super-secret-signing-key"), "Main YAML must NEVER contain raw secrets");
            Path secPath = ExternalSourcesConfig.secretsPathFor(cfgPath);
            assertTrue(Files.exists(secPath), "Isolated external-secrets.local.yaml must exist");
            assertTrue(Files.readString(secPath, StandardCharsets.UTF_8).contains("super-secret-signing-key"));

            // 3. Macro auto-failover + webhook alert
            MacroFactorService macroSvc = new MacroFactorService(
                    outDir, hub.httpFactory(), hub::getConfigSnapshot,
                    (toId, reason) -> {
                        try {
                            hub.switchMacroSource(toId, "AUTO_SYNC_FAILOVER", reason);
                            hub.notifyDataSourceFailoverAsync("MACRO", "m-primary", toId, "AUTO_SYNC_FAILOVER", reason);
                        } catch (Exception ignored) {}
                    });
            Map<String, Object> macroCtx = macroSvc.getContext(true);
            assertEquals(true, macroCtx.get("failoverOccurred"));
            assertEquals("m-backup", macroCtx.get("sourceId"));
            assertEquals("m-backup", hub.getConfigSnapshot().getMacro().getActiveSourceId());

            assertTrue(webhookReceived.await(3, TimeUnit.SECONDS), "Failover webhook alert must be dispatched");
            assertTrue(lastWebhookBody.get().contains("MACRO"));
            assertTrue(lastWebhookBody.get().contains("m-backup"));

            // 4. Calendar auto-failover
            EconomicCalendarService calSvc = new EconomicCalendarService(tickDir, 300, 300, hub.httpFactory());
            Map<String, Object> calRes = calSvc.syncFromConfiguredSources(
                    InstrumentRegistry.builtInDefaults(),
                    hub.getConfigSnapshot(),
                    false,
                    (toId, reason) -> {
                        try { hub.switchCalendarSource(toId, "AUTO_SYNC_FAILOVER", reason); } catch (Exception ignored) {}
                    });
            assertEquals(true, calRes.get("synced"));
            assertEquals(true, calRes.get("failoverOccurred"));
            assertEquals("c-backup", calRes.get("sourceId"));
            assertEquals("c-backup", hub.getConfigSnapshot().getCalendar().getActiveSourceId());
        } finally {
            mockHttp.stop(0);
        }
    }
}
