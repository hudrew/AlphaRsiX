package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.datasource.OutboundHttpClientFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MacroFactorServiceTest {
    @Test
    void failedVixAloneUsesBackupWithoutSwitchingPrimary(@TempDir Path output) throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/qt/stock/kline/get", exchange ->
                reply(exchange, exchange.getRequestURI().getQuery().contains("100.VIX") ? "[]" :
                        """
                        {"data":{"preKPrice":100,"klines":["2026-01-01,100,101"]}}
                        """));
        server.createContext("/backup", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            calls.add(query);
            reply(exchange, """
                        {"price":103,"prevClose":100}
                        """);
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var cfg = ExternalSourcesConfig.builtInDefaults();
            cfg.getProxy().setMode("DIRECT");
            cfg.getMacro().setSources(List.of(source("primary", "EASTMONEY", base),
                    source("backup", "CUSTOM_HTTP", base + "/backup")));
            cfg.getMacro().setActiveSourceId("primary");
            cfg.getMacro().setAutoSwitchEnabled(true);
            var service = new MacroFactorService(output, new OutboundHttpClientFactory(cfg.getProxy()), () -> cfg,
                    (id, reason) -> fail("Partial failover must not repoint the primary"));
            var context = service.getContext(true);
            assertEquals("primary", context.get("sourceId"));
            assertEquals(true, context.get("failoverOccurred"));
            assertEquals(1, calls.size());
            assertTrue(calls.getFirst().contains("code=VIX"));
            var factors = (List<?>) context.get("factors");
            var vix = factors.stream().map(Map.class::cast).filter(row -> "VIX".equals(row.get("code"))).findFirst().orElseThrow();
            assertEquals("backup", vix.get("sourceId"));
            assertEquals(true, vix.get("ok"));
            assertEquals(List.of(), context.get("missingFactors"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void missingValuesDoNotActAsZeroAndYamlCanOverrideWeights(@TempDir Path output) throws Exception {
        var file = output.resolve("macro-sensitivity.yaml");
        Files.writeString(file, "symbols: {AUDUSD: {VIX: 2}}");
        var context = Map.<String, Object>of("factors", List.of(Map.of("code", "VIX", "ok", true, "changePct", 4.0)));
        var service = new MacroFactorService(output, null, null, null, file);
        assertEquals("BULLISH", service.evaluateSymbolMacroBias("XAUUSD", context).bias());
        assertEquals("BEARISH", service.evaluateSymbolMacroBias("USDJPY", context).bias());
        assertEquals("BULLISH", service.evaluateSymbolMacroBias("AUDUSD", context).bias());
        assertEquals(List.of("DXY", "US10Y"), service.evaluateSymbolMacroBias("XAUUSD", context).missingFactors());
        var summary = MacroFactorService.evaluateSafeHavenAlpharsix(Map.of(
                "VIX", Map.of("ok", true, "changePct", 4.0)));
        assertEquals("NEUTRAL", summary.get("goldBias"));
        assertTrue(summary.get("summary").toString().contains("US10Y"));
    }

    private static ExternalSourcesConfig.MacroSourceEntry source(String id, String kind, String url) {
        var source = ExternalSourcesConfig.MacroSourceEntry.of(id, id, kind, true, 1, url, "", 3, "test", Map.of());
        source.setProxyPolicy("DIRECT");
        return source;
    }

    private static void reply(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }
}
