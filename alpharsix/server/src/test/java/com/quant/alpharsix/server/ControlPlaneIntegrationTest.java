package com.quant.alpharsix.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "alpharsix.server.live-sync-scheduler-enabled=false",
        "alpharsix.server.api-token=integration-admin",
        "alpharsix.dialogue.dev-enabled=false",
        "ALPHARSIX_DIALOGUE_OLLAMA_MODEL="
})
@DirtiesContext
class ControlPlaneIntegrationTest {
    private static final String BRIDGE_TOKEN = "integration-bridge";

    @TempDir
    static Path ROOT;

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper mapper;

    @Autowired
    AdminEventBus eventBus;

    @Autowired
    Mt5LocalQuoteStore quoteStore;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @DynamicPropertySource
    static void paths(DynamicPropertyRegistry properties) throws IOException {
        Files.writeString(ROOT.resolve("schema.sql"), "CREATE TABLE t_engine_run (run_id VARCHAR(64) PRIMARY KEY);");
        Files.writeString(ROOT.resolve("mt5-strategies.yaml"), """
                bridgeToken: %s
                strategies:
                  - strategyId: xau-trend-1001
                    magicNumber: 1001
                    name: Test trend strategy
                    symbol: XAUUSD
                    desiredMode: ON
                """.formatted(BRIDGE_TOKEN));
        Files.writeString(ROOT.resolve("mt5-backtest.yaml"), "agentToken: " + BRIDGE_TOKEN + "\n");
        properties.add("alpharsix.server.engine-config-path", () -> ROOT.resolve("alpharsix-engine-default.yaml").toString());
        properties.add("alpharsix.server.instruments-path", () -> ROOT.resolve("instruments.yaml").toString());
        properties.add("alpharsix.server.ai-config-path", () -> ROOT.resolve("ai-advisor-default.yaml").toString());
        properties.add("alpharsix.server.tick-dir", () -> ROOT.resolve("ticks").toString());
        properties.add("alpharsix.server.warmup-dir", () -> ROOT.resolve("warmup").toString());
        properties.add("alpharsix.server.output-dir", () -> ROOT.resolve("output").toString());
        properties.add("alpharsix.server.sql-schema-path", () -> ROOT.resolve("schema.sql").toString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer integration-admin")
                .header("X-MT5-Bridge-Token", BRIDGE_TOKEN);
    }

    private JsonNode json(HttpResponse<String> response) {
        return mapper.readTree(response.body());
    }

    @Test
    void formalDialogueIsClosedByDefaultAndHasNoWorkerOrRawInputRoute() throws Exception {
        String api = "/api/research/dialogue/dev";
        var status = http.send(request(api + "/readiness").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, status.statusCode(), status.body());
        assertFalse(json(status).at("/data/available").asBoolean(true));
        assertEquals("DEV_DISABLED", json(status).at("/data/reasonCode").asText());
        assertEquals(0, json(status).at("/data/inputs").size());
        var unauthorized = http.send(HttpRequest.newBuilder(uri(api + "/readiness")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, unauthorized.statusCode());
        String approvedShape = "{\"inputId\":\"" + java.util.UUID.randomUUID()
                + "\",\"confirmation\":true,\"idempotencyKey\":\"fixture-only\"}";
        assertEquals(503, postDialogue(api + "/runs", approvedShape).statusCode());
        // Path-like inputs are refused at the browser boundary even while the feature is disabled.
        assertEquals(400, postDialogue(api + "/runs",
                approvedShape.replace("\"confirmation\"", "\"path\":\"fixture-only\",\"confirmation\"")).statusCode());
    }

    @Test
    void dialogueResearchRequiresConfirmationAndCompletesOnlySyntheticScopedRun() throws Exception {
        String api = "/api/research/dialogue";
        String session = java.util.UUID.randomUUID().toString();
        String other = java.util.UUID.randomUUID().toString();
        var info = http.send(request(api + "/capabilities").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, info.statusCode(), info.body());
        assertEquals("SYNTHETIC", json(info).at("/data/classification").asText());
        assertFalse(json(info).at("/data/formalAvailable").asBoolean(true));
        assertFalse(json(info).at("/data/modelAvailable").asBoolean(true));
        var modelOff = postDialogue(api + "/draft",
                "{\"question\":\"黄金过去五秒是否顺势？\",\"useModel\":true}");
        assertEquals(200, modelOff.statusCode(), modelOff.body());
        assertEquals("LOCAL_TEMPLATE", json(modelOff).at("/data/source").asText());
        assertTrue(json(modelOff).at("/data/needsReview").toString().contains("本机模型未配置"));


        var noAuth = http.send(HttpRequest.newBuilder(uri(api + "/capabilities")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(401, noAuth.statusCode());

        var draft = postDialogue(api + "/draft", "{\"question\":\"黄金过去 5 秒或 10 秒，未来 30 秒是否顺势？\"}");
        assertEquals(200, draft.statusCode(), draft.body());
        assertEquals("LOCAL_TEMPLATE", json(draft).at("/data/source").asText());
        var card = json(draft).at("/data/card");
        assertEquals(5, card.path("observationSeconds").asInt());
        assertEquals(30, card.path("outcomeSeconds").asInt());
        String payload = """
                {"sessionId":"%s","card":%s,"dataVersion":"synthetic-xauusd-v1","confirmed":true}
                """.formatted(session, card);
        assertEquals(400, postDialogue(api + "/runs", payload.replace(":true", ":false")).statusCode());
        assertEquals(400, postDialogue(api + "/runs", payload.replace("synthetic-xauusd-v1", "HOLDOUT")).statusCode());
        assertEquals(400, postDialogue(api + "/runs", payload.replace("\"XAUUSD.s\"", "\"EURUSD\"")).statusCode());
        var first = postDialogue(api + "/runs", payload);
        assertEquals(200, first.statusCode(), first.body());
        String id = json(first).at("/data/id").asText();
        assertFalse(id.isEmpty());
        assertEquals(id, json(postDialogue(api + "/runs", payload)).at("/data/id").asText());

        var forbidden = http.send(request(api + "/runs/" + id + "?sessionId=" + other).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, forbidden.statusCode());
        assertEquals(404, postDialogue(api + "/runs/" + id + "/cancel",
                "{\"sessionId\":\"" + other + "\"}").statusCode());

        JsonNode done = json(first).path("data");
        long until = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (("QUEUED".equals(done.path("state").asText()) || "RUNNING".equals(done.path("state").asText()))
                && System.nanoTime() < until) {
            Thread.sleep(30);
            done = json(http.send(request(api + "/runs/" + id + "?sessionId=" + session)
                    .GET().build(), HttpResponse.BodyHandlers.ofString())).path("data");
        }
        assertEquals("COMPLETED", done.path("state").asText(), done.toString());
        assertEquals("INSUFFICIENT_EVIDENCE", done.at("/result/disposition").asText());
        assertFalse(done.at("/result/cells").isEmpty());
        assertTrue(done.path("cardHash").asText().matches("[0-9a-f]{64}"));
        assertTrue(done.at("/result/recommendedThreshold").isMissingNode());
        assertEquals("COMPLETED", json(postDialogue(api + "/runs/" + id + "/cancel",
                "{\"sessionId\":\"" + session + "\"}")).at("/data/state").asText());
    }

    private HttpResponse<String> postDialogue(String endpoint, String payload) throws Exception {
        return http.send(request(endpoint).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void replayReadsPinnedArchiveAndCannotPromoteItToLive() throws Exception {
        Path out = ROOT.resolve("output");
        Path live = Files.createDirectories(out.resolve("dashboard_data"));
        Path liveManifest = live.resolve("manifest.json");
        String liveJson = "{\"runId\":\"live-replay-fixture\"}";
        String savedManifest = Files.exists(liveManifest) ? Files.readString(liveManifest) : null;
        Files.writeString(liveManifest, liveJson);
        try {
            for (String id : List.of("history-one", "history-two")) {
                Path archive = Files.createDirectories(out.resolve("runs").resolve(id).resolve("dashboard_data"));
                Files.writeString(archive.resolve("manifest.json"), "{\"runId\":\"" + id
                        + "\",\"symbols\":[{\"symbol\":\"XAUUSD\",\"microSlices\":[\"2026-01-01\"]}]}");
                Path symbol = Files.createDirectories(archive.resolve("XAUUSD"));
                int price = "history-one".equals(id) ? 100 : 200;
                var bars = java.util.stream.IntStream.rangeClosed(1, 61).mapToObj(i ->
                        Map.of("t", i * 1000, "o", price, "h", price + 2, "l", price - 1, "c", price + 1,
                                "ema9", price, "rsi", 51.2, "private", "not part of the chart")).toList();
                Files.writeString(symbol.resolve("M5_bars_all.json"), mapper.writeValueAsString(Map.of(
                        "runId", id, "symbol", "XAUUSD", "timeframe", "M5", "slice", "all", "bars", bars,
                        "aiAssessments", List.of("private notes"))));
                Files.writeString(symbol.resolve("MICRO_bars_2026-01-01.json"), mapper.writeValueAsString(Map.of(
                        "symbol", "XAUUSD", "timeframe", "MICRO", "slice", "2026-01-01", "bars", bars)));
                Files.writeString(archive.resolve("matrix_snapshots.json"),
                        "{\"runId\":\"" + id + "\",\"frames\":[{\"utcMs\":"
                                + ("history-one".equals(id) ? 1000 : 2000) + ",\"symbols\":{}}]}");
                Files.writeString(archive.resolve("config_snapshot.json"), "{\"private\":true}");
            }
            var first = http.send(request("/api/runs/history-one/replay").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            var second = http.send(request("/api/runs/history-two/replay").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, first.statusCode(), first.body());
            assertEquals(200, second.statusCode(), second.body());
            assertEquals("history-one", json(first).path("data").path("runId").asText());
            assertEquals(1000, json(first).path("data").path("frames").path(0).path("utcMs").asLong(), first.body());
            assertEquals("history-two", json(second).path("data").path("runId").asText());
            assertFalse(first.body().contains("private"));
            assertEquals("2026-01-01", json(first).path("data").path("chartCatalog").path("XAUUSD").path(0).asText());

            String options = "?chartSymbol=XAUUSD&chartTf=M5&chartSlice=all";
            var chartOne = http.send(request("/api/runs/history-one/replay" + options).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            var chartTwo = http.send(request("/api/runs/history-two/replay" + options).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, chartOne.statusCode(), chartOne.body());
            assertEquals(200, chartTwo.statusCode(), chartTwo.body());
            var chart = json(chartTwo).path("data");
            assertEquals(60, chart.path("bars").size());
            assertEquals(2000, chart.path("previousBefore").asInt());
            assertEquals(100.0, json(chartOne).path("data").path("bars").path(0).path("o").asDouble());
            assertEquals(200.0, chart.path("bars").path(0).path("ema9").asDouble());
            assertFalse(chartTwo.body().contains("private"));
            var older = http.send(request("/api/runs/history-two/replay" + options + "&before=2000").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, older.statusCode(), older.body());
            assertEquals(1, json(older).path("data").path("bars").size());
            assertEquals(1000, json(older).path("data").path("bars").path(0).path("t").asInt());
            var micro = http.send(request("/api/runs/history-two/replay?chartSymbol=XAUUSD&chartTf=MICRO&chartSlice=2026-01-01")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, micro.statusCode(), micro.body());
            var invalid = http.send(request("/api/runs/history-two/replay?chartSymbol=XAUUSD&chartTf=MICRO&chartSlice=2026-02-01")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, invalid.statusCode(), invalid.body());
            Path chartPath = out.resolve("runs/history-two/dashboard_data/XAUUSD/M5_bars_all.json");
            Files.copy(out.resolve("runs/history-one/dashboard_data/XAUUSD/M5_bars_all.json"), chartPath,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            var wrongChart = http.send(request("/api/runs/history-two/replay" + options).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, wrongChart.statusCode(), wrongChart.body());

            var oldActivate = http.send(request("/api/runs/history-two/activate")
                    .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, oldActivate.statusCode(), oldActivate.body());
            assertEquals(liveJson, Files.readString(liveManifest));
            var missing = http.send(request("/api/runs/unknown/replay").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, missing.statusCode(), missing.body());

            Path inconsistent = out.resolve("runs/history-two/dashboard_data/matrix_snapshots.json");
            Files.writeString(inconsistent, "{\"runId\":\"history-one\",\"frames\":[]}");
            var wrongId = http.send(request("/api/runs/history-two/replay").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, wrongId.statusCode(), wrongId.body());
        } finally {
            if (savedManifest == null) Files.deleteIfExists(liveManifest);
            else Files.writeString(liveManifest, savedManifest);
        }
    }

    @Test
    void registersEveryLegacyHttpMethodAndPath() throws IOException {
        Set<String> actual = new TreeSet<>();
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            for (String path : mapping.getPatternValues()) {
                if (path.startsWith("/api/")) {
                    mapping.getMethodsCondition().getMethods().forEach(method -> actual.add(method + " " + path));
                }
            }
        });
        try (var input = getClass().getResourceAsStream("/legacy-api-routes.txt")) {
            assertNotNull(input);
            try (var lines = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                Set<String> expected = lines.lines().collect(Collectors.toCollection(TreeSet::new));
                expected.addAll(Set.of("GET /api/research", "POST /api/research/tasks",
                        "POST /api/research/tasks/{id}/{action:cancel|publish}", "POST /api/research/worker",
                        "GET /api/runs/{runId}/replay", "GET /api/research/offline",
                        "GET /api/research/plan", "PUT /api/research/plan",
                        "GET /api/ui/preferences", "PUT /api/ui/preferences", "GET /api/forecast/accuracy",
                        "GET /api/research/factor-train", "POST /api/research/factor-train",
                        "GET /api/research/factor-train/{experiment}/readiness",
                        "POST /api/research/factor-train/tasks/{id}/retry",
                        "POST /api/mt5/backtest/jobs/{jobId}/what-if", "POST /api/mt5/backtest/portfolio-analysis",
                        "GET /api/research/dialogue/capabilities", "POST /api/research/dialogue/draft",
                        "GET /api/research/dialogue/runs", "POST /api/research/dialogue/runs",
                        "GET /api/research/dialogue/runs/{id}", "POST /api/research/dialogue/runs/{id}/cancel",
                        "POST /api/research/dialogue/runs/{id}/retry",
                        "GET /api/research/dialogue/dev/readiness", "GET /api/research/dialogue/dev/runs",
                        "POST /api/research/dialogue/dev/runs", "GET /api/research/dialogue/dev/runs/{id}",
                        "POST /api/research/dialogue/dev/runs/{id}/cancel", "POST /api/research/dialogue/dev/runs/{id}/retry",
                        "GET /api/news/items", "GET /api/news/sources", "PUT /api/news/sources/{id}",
                        "DELETE /api/news/sources/{id}", "POST /api/news/sources/{id}/test",
                        "POST /api/news/sources/{id}/sync", "GET /api/cross-assets/snapshot"));
                assertEquals(expected, actual);
            }
        }
    }

    @Test
    void newReadOnlyBacktestAnalysisDoesNotAcceptBridgeCredentials() throws Exception {
        for (String path : List.of("/api/mt5/backtest/jobs/missing/what-if",
                "/api/mt5/backtest/portfolio-analysis")) {
            var res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("X-MT5-Bridge-Token", BRIDGE_TOKEN).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, res.statusCode(), res.body());
            var invalid = http.send(request(path).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, invalid.statusCode(), invalid.body());
        }
    }

    @Test
    void copilotUnapprovedResearchCannotExposeAnythingBeyondUnavailable() throws Exception {
        String requestJson = """
                {"symbol":"XAUUSD","timeframe":"M5","pageContext":{
                   "page":"research","intent":"SUGGEST_FACTORS",
                   "trialId":"32f836df-b7fa-4d6e-96c9-c9d2f0db472f","classification":"HOLDOUT",
                   "rawPartition":"/private/never-return-this"
                }}
                """;
        var req = request("/api/ai/diagnose").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestJson)).build();
        var response = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        var payload = json(response).path("data");
        assertEquals("EVIDENCE_UNAVAILABLE", payload.path("status").asText(), response.body());
        assertEquals("HUMAN_REVIEW_ONLY", payload.path("disposition").asText());
        assertFalse(response.body().contains("never-return-this") || response.body().contains("32f836df"));
        assertFalse(payload.has("facts") || payload.has("assessment"));
    }

    @Test
    void forecastAccuracyReturnsEmptyEvidenceWithoutChangingState() throws Exception {
        var response = http.send(request("/api/forecast/accuracy").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        var overall = com.quant.alpharsix.server.framework.util.JsonYamlUtils.jsonMapper().readTree(response.body()).path("data").path("overall");
        assertEquals(0, overall.path("forecasts").asInt(-1), response.body());
        assertEquals(0, overall.path("observed").asInt(-1), response.body());
        assertFalse(overall.path("directionHitRate").isNumber(), response.body());
    }

    @Test
    void liveSyncKeepsGeneratedTicksAndWarmupOutOfHistoricalInputs() throws Exception {
        Path brokerTick = ROOT.resolve("ticks/XAUUSD.csv");
        Path brokerWarmup = ROOT.resolve("warmup/XAUUSD_H1.csv");
        Files.createDirectories(brokerTick.getParent());
        Files.createDirectories(brokerWarmup.getParent());
        String tick = "<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n"
                + "2026.12.14\t12:00:00.000\t2650.00\t2650.15\t\t1\n";
        String warmup = "<DATE>\t<TIME>\t<OPEN>\t<HIGH>\t<LOW>\t<CLOSE>\t<TICKVOL>\t<VOL>\t<SPREAD>\n"
                + "2026.12.14\t10:00:00\t2649.00\t2651.00\t2648.50\t2650.00\t25\t0\t0\n";
        Files.writeString(brokerTick, tick);
        Files.writeString(brokerWarmup, warmup);
        long minute = Instant.now().getEpochSecond() / 60 * 60;
        var fixture = quoteStore.ingest(Map.of("accountId", "TEST_QUOTES", "server", "ISOLATED",
                "symbols", List.of(Map.of("symbol", "XAUUSD", "bid", 3730.1, "ask", 3730.35,
                        "m1", List.of(List.of(minute - 120, 3728.0, 3731.0, 3727.5, 3729.5, 180),
                                      List.of(minute - 60, 3729.5, 3730.8, 3729.0, 3730.2, 210)),
                        "h1", List.of(List.of(minute - 7200, 3720.0, 3732.0, 3718.0, 3729.5, 4500)),
                        "d1", List.of(List.of(minute - 172800, 3700.0, 3740.0, 3690.0, 3729.5, 10000))))));
        assertEquals(true, fixture.get("ok"));

        var synced = http.send(request("/api/live/sync").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        """
                        {"symbols":["XAUUSD"],"sourceId":"mt5-local","totalMinutes":120,
                         "warmupCacheSec":0,"threads":1,"aiMode":"off"}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, synced.statusCode(), synced.body());
        assertTrue(json(synced).path("data").path("refresh").path("refreshed").asBoolean(), synced.body());

        Path live = ROOT.resolve("output/live_inputs");
        assertTrue(Files.readString(live.resolve("ticks/XAUUSD.csv")).contains("3730."));
        var syncGold = json(synced).at("/data/sync/symbols/XAUUSD");
        String sourceKey = syncGold.path("warmupSourceKey").asText();
        assertTrue(sourceKey.matches("[a-f0-9]{64}"), synced.body());
        assertTrue(Files.isRegularFile(live.resolve("warmup").resolve(sourceKey).resolve("XAUUSD_H1.csv")));
        assertFalse(Files.isRegularFile(live.resolve("warmup/XAUUSD_H1.csv")));
        var manifest = com.quant.alpharsix.server.framework.util.JsonYamlUtils.jsonMapper()
                .readTree(ROOT.resolve("output/dashboard_data/active_manifest.json").toFile());
        Path generation = com.quant.alpharsix.backtest.report.DashboardGeneration.active(ROOT.resolve("output"));
        var charts = com.quant.alpharsix.server.framework.util.JsonYamlUtils.jsonMapper()
                .readTree(generation.resolve("XAUUSD/M5_bars_all.json").toFile());
        assertEquals(manifest.path("runId").asText(), charts.path("runId").asText());
        assertEquals(generation.getFileName().toString(), manifest.path("generation").asText());
        assertEquals("MT5_QUOTE", manifest.at("/marketDataBySymbol/XAUUSD/spreadSource").asText());
        assertEquals(.25, manifest.at("/marketDataBySymbol/XAUUSD/spreadPrice").asDouble(), 1e-9);
        assertEquals(tick, Files.readString(brokerTick));
        assertEquals(warmup, Files.readString(brokerWarmup));

        var historical = http.send(request("/api/live/sync").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        """
                        {"symbols":["XAUUSD"],"sourceId":"local-csv","totalMinutes":120,"threads":1,"aiMode":"off"}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, historical.statusCode(), historical.body());
        assertTrue(json(historical).path("data").path("sync").path("symbols").path("XAUUSD")
                .path("localReuse").asBoolean(), historical.body());
        assertEquals(tick, Files.readString(brokerTick));
    }

    @Test
    void researchDefaultsClosed() throws Exception {
        var state = http.send(request("/api/research").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, state.statusCode());
        assertTrue(json(state).path("disabled").asBoolean());
        var claim = http.send(HttpRequest.newBuilder(uri("/api/research/worker"))
                .header("X-Research-Key","x".repeat(32))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, claim.statusCode());
    }

    @Test
    void researchPlanConfigRoundTripAndValidation() throws Exception {
        var getResp = http.send(request("/api/research/plan").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, getResp.statusCode());
        JsonNode initial = json(getResp).path("data");
        assertEquals("XAUUSD", initial.path("config").path("symbols").get(0).asText());
        assertEquals("US_DST_EET", initial.path("config").path("clock").asText());
        assertFalse(initial.path("config").path("requireExplicitFinancingOnRollover").asBoolean());

        String updateBody = """
                {
                  "config": {
                    "symbols": ["XAUUSD"],
                    "version": "alpha-001-xauusd-web-v1",
                    "hours": 72,
                    "delayMs": 250,
                    "maxAgeMs": 5000,
                    "gapMs": 300000,
                    "quantity": 1,
                    "barrierAtr": 1.5,
                    "accountCurrency": "USD",
                    "feeModel": "PER_LOT",
                    "feeBps": 0,
                    "clock": "UTC",
                    "calendar": "NY_17_V2",
                    "instrumentType": "SPOT",
                    "seed": 1729,
                    "draws": 2000,
                    "minimumBlocks": 60,
                    "minimumGroup": 50,
                    "minimumCoverage": 0.1,
                    "taxBps": 0,
                    "financingLongPerLotPerDayUsd": -28.5,
                    "financingShortPerLotPerDayUsd": 12.0,
                    "financingTripleDay": "WEDNESDAY",
                    "requireExplicitFinancingOnRollover": true,
                    "minEconomicDeltaBp": 2.5,
                    "staticSessionUtcHours": [7, 8, 9, 10, 11, 12, 13, 14, 15, 16],
                    "alphaLevel": 0.05,
                    "minValidBootstrapRatio": 0.95,
                    "marketClosures": [
                      {"startMs": 1767225600000, "endMs": 1767308400000, "reason": "2026 New Year"}
                    ]
                  }
                }
                """;
        var putResp = http.send(request("/api/research/plan")
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(updateBody)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, putResp.statusCode(), putResp.body());
        JsonNode saved = json(putResp).path("data");
        assertTrue(saved.path("saved").asBoolean());
        assertEquals("UTC", saved.path("config").path("clock").asText());
        assertEquals(-28.5, saved.path("config").path("financingLongPerLotPerDayUsd").asDouble(), 1e-6);
        assertTrue(Files.isRegularFile(ROOT.resolve("xauusd-pilot-real.yaml")));

        var badResp = http.send(request("/api/research/plan")
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("""
                        {"config":{"symbols":["XAUUSD"],"version":"v1","hours":72,"delayMs":250,"maxAgeMs":5000,"gapMs":300000,"quantity":1,"barrierAtr":1.5,"seed":1,"draws":200,"minimumBlocks":2,"minimumGroup":2,"minimumCoverage":0.1,"clock":"BAD_CLOCK"}}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, badResp.statusCode());

        // Verify specSha256 on /api/instruments and researchPlan path on /api/system/status
        var instResp = http.send(request("/api/instruments").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, instResp.statusCode());
        assertEquals(64, json(instResp).path("data").path("specSha256").asText().length());

        var sysResp = http.send(request("/api/system/status").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, sysResp.statusCode());
        assertTrue(json(sysResp).path("data").path("paths").path("researchPlan").asText().endsWith("xauusd-pilot-real.yaml"));

        // Verify /api/research/offline exposes TRAIN runs while strictly filtering out HOLDOUT
        Path trainRun = ROOT.resolve("output/research_pilot/pilot_train_demo/report");
        Path holdoutRun = ROOT.resolve("output/research_pilot/pilot_holdout_leak/report");
        Files.createDirectories(trainRun);
        Files.createDirectories(holdoutRun);
        Files.writeString(trainRun.resolve("summary.json"),
                "{\"classification\":\"TRAIN\",\"universe_scope\":\"SINGLE_INSTRUMENT_PILOT\",\"symbols\":[\"XAUUSD\"],\"samples\":12,\"verified\":true,\"results\":{}}");
        Files.writeString(holdoutRun.resolve("summary.json"),
                "{\"classification\":\"HOLDOUT\",\"universe_scope\":\"SINGLE_INSTRUMENT_PILOT\",\"symbols\":[\"XAUUSD\"],\"samples\":99,\"verified\":true,\"results\":{}}");

        var offlineResp = http.send(request("/api/research/offline").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, offlineResp.statusCode());
        JsonNode offlineRuns = json(offlineResp).path("data").path("runs");
        assertEquals(1, offlineRuns.size());
        assertEquals("pilot_train_demo", offlineRuns.get(0).path("runId").asText());
        assertEquals("TRAIN", offlineRuns.get(0).path("classification").asText());
    }

    @Test
    void appliesTraceAndErrorsWithoutWrappingExternalClientsOrDocs() throws Exception {
        var options = http.send(HttpRequest.newBuilder(uri("/api/tasks"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(204, options.statusCode(), options.body());

        var denied = http.send(HttpRequest.newBuilder(uri("/api/tasks")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, denied.statusCode(), denied.body());
        assertEquals(10101, json(denied).path("code").asInt());
        assertEquals(denied.headers().firstValue("X-Trace-Id").orElseThrow(), json(denied).path("traceId").asText());

        var ok = http.send(request("/api/instruments/").header("X-Trace-Id", "integration-trace").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ok.statusCode(), ok.body());
        assertTrue(json(ok).path("data").path("instruments").isArray(), ok.body());
        assertEquals("integration-trace", json(ok).path("traceId").asText());
        assertEquals(5, json(ok).size(), ok.body());

        var invalid = http.send(request("/api/tasks").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"symbols\":[\"\"]}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, invalid.statusCode(), invalid.body());
        assertEquals(10002, json(invalid).path("code").asInt(), invalid.body());

        var malformed = http.send(request("/api/config/engine").header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(400, malformed.statusCode(), malformed.body());
        assertEquals(10004, json(malformed).path("code").asInt());

        var bridgeDenied = http.send(HttpRequest.newBuilder(uri("/api/mt5/bridge/heartbeat"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(401, bridgeDenied.statusCode(), bridgeDenied.body());
        assertTrue(json(bridgeDenied).has("error"));
        assertFalse(json(bridgeDenied).has("data"));

        var agent = http.send(HttpRequest.newBuilder(uri("/api/mt5/backtest/agent/poll"))
                .header("X-MT5-Bridge-Token", BRIDGE_TOKEN).POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, agent.statusCode(), agent.body());
        assertFalse(json(agent).has("data"));

        var methodNotAllowed = http.send(request("/api/tasks").DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, methodNotAllowed.statusCode(), methodNotAllowed.body());

        var docs = http.send(request("/v3/api-docs").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, docs.statusCode(), docs.body());
        assertTrue(json(docs).path("openapi").asText().startsWith("3.1"));
        assertTrue(json(docs).path("paths").has("/api/mt5/bridge/heartbeat"));
    }

    @Test
    void acceptsLegacyCsvUploadsAndMultipartFiles() throws Exception {
        String csv = "timestamp,bid,ask\n2026-01-01 00:00:00,1.1,1.2\n";
        var raw = http.send(request("/api/data/upload?filename=legacy.csv")
                .header("Content-Type", "text/csv")
                .POST(HttpRequest.BodyPublishers.ofString(csv)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, raw.statusCode(), raw.body());
        assertEquals("legacy.csv", json(raw).path("data").path("fileName").asText());
        assertEquals(csv, Files.readString(ROOT.resolve("ticks/legacy.csv")));

        String multipart = "--upload-boundary\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"multipart.csv\"\r\n"
                + "Content-Type: text/csv\r\n\r\n" + csv + "\r\n--upload-boundary--\r\n";
        var upload = http.send(request("/api/data/upload?kind=warmup")
                .header("Content-Type", "multipart/form-data; boundary=upload-boundary")
                .POST(HttpRequest.BodyPublishers.ofString(multipart)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, upload.statusCode(), upload.body());
        assertEquals("multipart.csv", json(upload).path("data").path("fileName").asText());
        assertEquals(csv, Files.readString(ROOT.resolve("warmup/multipart.csv")));
    }

    @Test
    @org.junit.jupiter.api.Timeout(25)
    void streamsHandshakeAndDomainEvents() throws Exception {
        var response = http.send(request("/api/stream/events").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        try (var input = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertEquals("event:CONNECTED", input.readLine());
            String line;
            while ((line = input.readLine()) != null && !line.isEmpty()) {
                // Read the rest of the CONNECTED frame.
            }
            eventBus.publish("CONFIG_CHANGED", java.util.Map.of("configKey", "engine"));
            assertTrue(input.readLine().startsWith("id:"));
            assertEquals("event:CONFIG_CHANGED", input.readLine());
            assertTrue(input.readLine().contains("configKey"));
        }
    }

    private static final String SAMPLE_EN_HTML = """
            <html><body>
            <table>
              <tr><td>Expert:</td><td>GoldBreakoutEA</td><td>Symbol:</td><td>XAUUSD (Gold vs US Dollar)</td></tr>
              <tr><td>Period:</td><td>H1 (2025.01.01 - 2025.06.30)</td><td>Currency:</td><td>USD</td></tr>
              <tr><td>Initial Deposit:</td><td>10 000.00</td><td>Total Net Profit:</td><td>1 850.50</td></tr>
              <tr><td>Gross Profit:</td><td>4 250.50</td><td>Gross Loss:</td><td>-2 400.00</td></tr>
              <tr><td>Profit Factor:</td><td>1.77</td><td>Expected Payoff:</td><td>37.01</td></tr>
              <tr><td>Recovery Factor:</td><td>2.64</td><td>Sharpe Ratio:</td><td>1.68</td></tr>
              <tr><td>Balance Drawdown Maximal:</td><td>700.00 (6.50%)</td><td>Equity Drawdown Maximal:</td><td>780.00 (7.20%)</td></tr>
              <tr><td>Total Trades:</td><td>50</td><td>Profit Trades (% of total):</td><td>29 (58.00%)</td></tr>
              <tr><td>Inputs:</td><td>InpLots=0.10</td></tr>
              <tr><td>InpStopLossPts=320</td></tr>
              <tr><td>InpTakeProfitPts=520</td></tr>
              <tr><td colspan="13">Deals</td></tr>
              <tr><th>Time</th><th>Deal</th><th>Symbol</th><th>Type</th><th>Direction</th><th>Volume</th><th>Price</th><th>Order</th><th>Commission</th><th>Swap</th><th>Profit</th><th>Balance</th><th>Comment</th></tr>
              <tr><td>2025.01.05 08:00:00</td><td>1</td><td>XAUUSD</td><td>buy</td><td>in</td><td>0.10</td><td>2650.00</td><td>101</td><td>-0.70</td><td>0.00</td><td>0.00</td><td>9999.30</td><td>entry</td></tr>
              <tr><td>2025.01.05 11:00:00</td><td>2</td><td>XAUUSD</td><td>sell</td><td>out</td><td>0.10</td><td>2668.00</td><td>101</td><td>-0.70</td><td>0.00</td><td>180.00</td><td>10178.60</td><td>tp</td></tr>
              <tr><td>2025.01.06 14:00:00</td><td>3</td><td>XAUUSD</td><td>sell</td><td>in</td><td>0.10</td><td>2670.00</td><td>102</td><td>-0.70</td><td>0.00</td><td>0.00</td><td>10177.90</td><td>entry</td></tr>
              <tr><td>2025.01.06 18:00:00</td><td>4</td><td>XAUUSD</td><td>buy</td><td>out</td><td>0.10</td><td>2682.00</td><td>102</td><td>-0.70</td><td>-1.00</td><td>-120.00</td><td>10056.20</td><td>sl</td></tr>
            </table>
            </body></html>
            """;

    @Test
    void adminRestApisServeStatusInstrumentsConfigAndAsyncTask() throws Exception {
        // 1. System status
        HttpResponse<String> status = http.send(
                request("/api/system/status").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, status.statusCode(), status.body());
        assertTrue(status.body().contains("\"status\":\"UP\""));
        JsonNode ops = json(status).path("data");
        assertTrue(ops.path("marketPipeline").path("symbols").isArray());
        assertTrue(ops.path("marketPipeline").path("publicationState").isTextual());
        assertEquals("BACKTEST", ops.path("taskQueue").path("scope").asText());
        assertTrue(ops.path("storage").path("output").path("state").isTextual());

        // 2. Instruments GET
        HttpResponse<String> insts = http.send(
                request("/api/instruments").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, insts.statusCode(), insts.body());
        assertTrue(insts.body().contains("XAUUSD"));

        // 3. Complete a synthetic backtest without changing the active LIVE dataset.
        Path activeData = ROOT.resolve("output/dashboard_data");
        Files.createDirectories(activeData);
        Path liveManifest = activeData.resolve("manifest.json");
        Path livePayload = activeData.resolve("cross_symbol_analytics.json");
        String liveManifestJson = "{\"runId\":\"live-integration-fixture\",\"sourceId\":\"LIVE\"}";
        String livePayloadJson = "{\"symbols\":[]}";
        Files.writeString(liveManifest, liveManifestJson);
        Files.writeString(livePayload, livePayloadJson);
        String submitBody = "{\"symbols\":[\"XAUUSD\"],\"sourceMode\":\"SYNTHETIC\",\"aiMode\":\"mock\",\"demoHours\":4,\"threads\":1,\"exportFeatures\":false}";
        HttpResponse<String> submitted = http.send(
                request("/api/tasks")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(submitBody)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(202, submitted.statusCode(), submitted.body());
        assertTrue(submitted.body().contains("task_"));

        // Poll until completed (max 15s)
        String taskId = json(submitted).path("data").path("taskId").asText();
        assertFalse(taskId.isBlank(), submitted.body());
        String archivedRunId = null;
        for (int i = 0; i < 60 && archivedRunId == null; i++) {
            HttpResponse<String> list = http.send(
                    request("/api/tasks").GET().build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            for (JsonNode task : json(list).path("data").path("tasks")) {
                if (!taskId.equals(task.path("taskId").asText())) continue;
                assertNotEquals("FAILED", task.path("status").asText(), task.toString());
                if ("COMPLETED".equals(task.path("status").asText())) {
                    archivedRunId = task.path("runId").asText();
                }
            }
            if (archivedRunId == null) Thread.sleep(250);
        }
        assertNotNull(archivedRunId, "Submitted backtest task should finish with COMPLETED");
        assertFalse(archivedRunId.isBlank());
        assertEquals(liveManifestJson, Files.readString(liveManifest));
        assertEquals(livePayloadJson, Files.readString(livePayload));
        assertTrue(Files.isRegularFile(ROOT.resolve("output/runs").resolve(archivedRunId)
                .resolve("dashboard_data/manifest.json")));
        HttpResponse<String> report = http.send(
                request("/api/runs/" + archivedRunId + "/report/summary").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, report.statusCode(), report.body());
        assertTrue(Files.exists(ROOT.resolve("output").resolve("tasks_history.json")), "Task history must be persisted");

        // 4. On-demand AI diagnosis API
        String diagBody = "{\"symbol\":\"XAUUSD\",\"timeframe\":\"M15\",\"utcTimestampMs\":1767571200000,\"alpharsix\":\"HIGH_VOL_TREND\",\"direction\":\"BULLISH\",\"confidence\":0.62,\"closePrice\":2655.0,\"spreadPips\":1.8,\"atrRatio\":1.55,\"volPercentile\":0.82,\"efficiencyRatio\":0.58,\"rangePosition\":0.88,\"adx\":26.5,\"choppinessIndex\":38.0,\"extraScore\":0.22,\"executionHaltActive\":false,\"intradayAlignmentScore\":55,\"macroAlignmentScore\":45,\"overallAlignmentScore\":50}";
        HttpResponse<String> diagResp = http.send(
                request("/api/ai/diagnose")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(diagBody)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        // Historical request with fabricated browser fields must not fabricate a server-side context.
        assertEquals(400, diagResp.statusCode(), diagResp.body());
        assertTrue(diagResp.body().contains("Published diagnosis data unavailable"), diagResp.body());

        // 5. On-demand News Impact API
        String newsBody = "{\"symbol\":\"XAUUSD\",\"currency\":\"USD\",\"importance\":\"HIGH\",\"eventName\":\"US Non-Farm Payrolls (NFP)\"}";
        HttpResponse<String> newsResp = http.send(
                request("/api/ai/news-impact")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(newsBody)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, newsResp.statusCode(), newsResp.body());
        assertTrue(newsResp.body().contains("EXTREME"));

        // 6. Alert config GET/PUT with monitoredSymbols persistence (must preserve indicator params)
        String putAlertBody = "{\"alerts\":{\"enabled\":true,\"cooldownSec\":180,\"minSeverity\":\"MEDIUM\",\"monitoredSymbols\":[\"xauusd\",\"EURUSD\"],\"monitoredTimeframes\":[\"M15\",\"H1\"],\"enableEmaCross\":true,\"enableMacdCross\":false,\"enableRsiExtreme\":true,\"enableKdjCross\":true,\"enableBollBreakout\":true,\"enableBollSqueeze\":true,\"enablePocBreakout\":true,\"enableVolumeSpike\":true,\"enableAlpharsixResonance\":true,\"webhookEnabled\":false,\"webhookUrl\":\"\"}}";
        HttpResponse<String> putAlertResp = http.send(
                request("/api/alerts/config")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(putAlertBody)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, putAlertResp.statusCode(), putAlertResp.body());
        assertTrue(putAlertResp.body().contains("XAUUSD"));
        assertTrue(putAlertResp.body().contains("EURUSD"));

        HttpResponse<String> getAlertResp = http.send(
                request("/api/alerts/config").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, getAlertResp.statusCode(), getAlertResp.body());
        assertTrue(getAlertResp.body().contains("XAUUSD"));
        assertTrue(getAlertResp.body().contains("MEDIUM"));

        // 7. Economic calendar CRUD + indicator linkage outlook APIs
        HttpResponse<String> calList = http.send(
                request("/api/calendar/events").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, calList.statusCode(), calList.body());
        assertTrue(calList.body().contains("NFP"));

        String createEv = "{\"eventId\":\"CUSTOM_NFP_1\",\"eventUtcMs\":1799000000000,\"currency\":\"USD\",\"importance\":\"HIGH\",\"eventName\":\"Custom NFP Event\",\"forecast\":\"180K\",\"previous\":\"190K\",\"actual\":\"150K\",\"category\":\"NFP\",\"goldImpactMode\":\"INVERSE_USD\"}";
        HttpResponse<String> createdEv = http.send(
                request("/api/calendar/events")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(createEv)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(201, createdEv.statusCode(), createdEv.body());
        assertTrue(createdEv.body().contains("BULLISH_GOLD"));

        HttpResponse<String> outlookResp = http.send(
                request("/api/calendar/outlook?symbol=XAUUSD&eventId=CUSTOM_NFP_1").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, outlookResp.statusCode(), outlookResp.body());
        assertTrue(outlookResp.body().contains("scenarios"));
        assertTrue(outlookResp.body().contains("postEventVerdict"));

        HttpResponse<String> delEv = http.send(
                request("/api/calendar/events/CUSTOM_NFP_1").DELETE().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, delEv.statusCode(), delEv.body());
        assertTrue(delEv.body().contains("\"deleted\":true"));

        // 8. Quartz lightweight scheduler status, config persistence & invalid cron validation
        assertTrue(status.body().contains("liveSyncScheduler"));
        assertTrue(status.body().contains("Quartz 2.5.0"));

        HttpResponse<String> schedStatus = http.send(
                request("/api/scheduler/status").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, schedStatus.statusCode(), schedStatus.body());
        assertTrue(schedStatus.body().contains("\"state\":\"DISABLED\""));

        String putSchedBody = "{\"enabled\":false,\"intervalSec\":60,\"cronExpression\":\"0 * * * * ?\",\"symbols\":[\"xauusd\",\"EURUSD\"],\"totalMinutes\":720,\"warmupCacheSec\":600,\"aiMode\":\"mock\",\"threads\":4}";
        HttpResponse<String> putSchedResp = http.send(
                request("/api/scheduler/config")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(putSchedBody)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, putSchedResp.statusCode(), putSchedResp.body());
        assertTrue(putSchedResp.body().contains("0 * * * * ?"));
        assertTrue(Files.exists(ROOT.resolve("scheduler-default.yaml")));

        String badCronBody = "{\"enabled\":false,\"intervalSec\":60,\"cronExpression\":\"INVALID_CRON\"}";
        HttpResponse<String> badCronResp = http.send(
                request("/api/scheduler/config")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(badCronBody)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(400, badCronResp.statusCode(), badCronResp.body());

        // 9. K-line Data Source Management, Auto-Switch Toggle, Real-time Switch & Health Check APIs
        assertTrue(status.body().contains("activeKlineSource"));

        HttpResponse<String> dsList = http.send(
                request("/api/datasources").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, dsList.statusCode(), dsList.body());
        assertTrue(dsList.body().contains("yahoo-query1"));
        assertTrue(dsList.body().contains("local-csv"));

        // Toggle auto-switch OFF then ON
        HttpResponse<String> autoOff = http.send(
                request("/api/datasources/auto-switch")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"enabled\":false}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, autoOff.statusCode(), autoOff.body());
        assertTrue(autoOff.body().contains("\"autoSwitchEnabled\":false"));
        assertTrue(Files.exists(ROOT.resolve("kline-datasources.yaml")));

        // Create a custom source, switch to local-csv, test local-csv, then delete custom source
        String createDs = "{\"id\":\"test-custom\",\"name\":\"Test Custom\",\"type\":\"CUSTOM_HTTP\",\"enabled\":false,\"priority\":20,\"baseUrl\":\"http://127.0.0.1:9999/klines\",\"timeoutSec\":5}";
        HttpResponse<String> createdDs = http.send(
                request("/api/datasources")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(createDs)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(201, createdDs.statusCode(), createdDs.body());
        assertTrue(createdDs.body().contains("test-custom"));

        HttpResponse<String> switchResp = http.send(
                request("/api/datasources/switch")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"sourceId\":\"local-csv\",\"triggerSync\":false}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, switchResp.statusCode(), switchResp.body());
        assertTrue(switchResp.body().contains("\"activeSourceId\":\"local-csv\""));

        HttpResponse<String> testLocal = http.send(
                request("/api/datasources/local-csv/test")
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, testLocal.statusCode(), testLocal.body());
        assertTrue(testLocal.body().contains("\"sourceId\":\"local-csv\""));

        HttpResponse<String> delDs = http.send(
                request("/api/datasources/test-custom").DELETE().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, delDs.statusCode(), delDs.body());
        assertFalse(delDs.body().contains("\"id\":\"test-custom\""));

        // 10. AI Model Configuration Registry, Isolated Local Secret Store, Task Routing & Test API
        HttpResponse<String> getAi = http.send(
                request("/api/config/ai").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, getAi.statusCode(), getAi.body());
        assertTrue(getAi.body().contains("dashscope-qwen-plus"));
        assertTrue(getAi.body().contains("modelStatuses"));
        assertTrue(getAi.body().contains("presets"));

        String putAiPayload = """
                {
                  "config": {
                    "mode": "mock",
                    "activeModelId": "dashscope-qwen-plus",
                    "fallbackModelId": "ollama-qwen25",
                    "promptVersion": "v1.8-masked",
                    "timeoutMs": 2000,
                    "grayZoneConfidenceMin": 0.45,
                    "grayZoneConfidenceMax": 0.72,
                    "triggerOnHighTimeframeClose": ["M15", "H1", "H4", "D1"],
                    "triggerOnMacroConflict": true,
                    "allowGrayZoneVeto": true,
                    "taskRoutes": {
                      "alpharsixReviewModelId": "",
                      "newsImpactModelId": "",
                      "sessionBriefingModelId": "custom-reasoner"
                    },
                    "models": [
                      {
                        "id": "dashscope-qwen-plus",
                        "name": "Qwen Plus",
                        "protocol": "DASHSCOPE",
                        "vendor": "dashscope",
                        "enabled": true,
                        "modelName": "qwen-plus",
                        "baseUrl": "https://dashscope.aliyuncs.com/compatible-mode/v1",
                        "apiKeyEnv": "DASHSCOPE_API_KEY",
                        "temperature": 0.1,
                        "maxTokens": 1024,
                        "timeoutMs": 0,
                        "maxRetries": 0,
                        "responseFormat": "AUTO"
                      },
                      {
                        "id": "custom-reasoner",
                        "name": "DeepSeek Reasoner",
                        "protocol": "OPENAI_COMPATIBLE",
                        "vendor": "deepseek",
                        "enabled": true,
                        "modelName": "deepseek-reasoner",
                        "baseUrl": "https://api.deepseek.com/v1",
                        "apiKeyEnv": "DEEPSEEK_API_KEY",
                        "temperature": 0.1,
                        "maxTokens": 2048,
                        "timeoutMs": 5000,
                        "maxRetries": 0,
                        "responseFormat": "JSON_OBJECT"
                      },
                      {
                        "id": "ollama-qwen25",
                        "name": "Ollama Local",
                        "protocol": "OLLAMA",
                        "vendor": "ollama",
                        "enabled": true,
                        "modelName": "qwen2.5:14b",
                        "baseUrl": "http://127.0.0.1:11434",
                        "baseUrlEnv": "OLLAMA_BASE_URL",
                        "temperature": 0.1,
                        "maxTokens": 1024,
                        "timeoutMs": 0,
                        "maxRetries": 0,
                        "responseFormat": "AUTO"
                      }
                    ]
                  },
                  "secretUpdates": {
                    "custom-reasoner": "sk-local-secret-demo-7788"
                  }
                }
                """;
        HttpResponse<String> putAi = http.send(
                request("/api/config/ai")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(putAiPayload)).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, putAi.statusCode(), putAi.body());
        assertTrue(putAi.body().contains("\"saved\":true"));
        assertTrue(putAi.body().contains("LOCAL_SECRET"));
        assertTrue(putAi.body().contains("sk-l****7788"));
        assertFalse(putAi.body().contains("sk-local-secret-demo-7788"), "API response must NEVER expose plaintext key");

        assertTrue(Files.exists(ROOT.resolve("ai-advisor-default.yaml")));
        assertFalse(Files.readString(ROOT.resolve("ai-advisor-default.yaml")).contains("sk-local-secret-demo-7788"), "Shared YAML must NEVER contain plaintext key");
        assertTrue(Files.exists(ROOT.resolve("ai-secrets.local.yaml")));

        // Activate custom-reasoner as primary model
        HttpResponse<String> actAi = http.send(
                request("/api/ai/models/activate")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"modelId\":\"custom-reasoner\",\"target\":\"ACTIVE\"}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, actAi.statusCode(), actAi.body());
        assertTrue(actAi.body().contains("\"activeModelId\":\"custom-reasoner\""));

        // Test missing-key model returns structured failure without throwing 500
        HttpResponse<String> testAi = http.send(
                request("/api/ai/models/test")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"modelId\":\"dashscope-qwen-plus\"}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, testAi.statusCode(), testAi.body());
        assertTrue(testAi.body().contains("\"modelId\":\"dashscope-qwen-plus\""));

        // 11. Unified External Sources Hub APIs (overview, proxy, macro, calendar, webhooks, AI quick-switch)
        HttpResponse<String> extOverview = http.send(
                request("/api/external-sources/overview").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, extOverview.statusCode(), extOverview.body());
        assertTrue(extOverview.body().contains("\"kline\""));
        assertTrue(extOverview.body().contains("\"macro\""));
        assertTrue(extOverview.body().contains("\"calendar\""));
        assertTrue(extOverview.body().contains("\"webhooks\""));
        assertTrue(extOverview.body().contains("\"proxy\""));

        HttpResponse<String> putProxy = http.send(
                request("/api/external-sources/proxy")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("{\"mode\":\"DIRECT\",\"connectTimeoutSec\":6,\"noProxyHosts\":[\"localhost\",\"127.0.0.1\"]}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, putProxy.statusCode(), putProxy.body());
        assertTrue(putProxy.body().contains("\"mode\":\"DIRECT\""));
        assertTrue(Files.exists(ROOT.resolve("external-sources.yaml")));

        HttpResponse<String> switchMacro = http.send(
                request("/api/external-sources/macro/switch")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"sourceId\":\"yahoo-macro-q2\"}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, switchMacro.statusCode(), switchMacro.body());
        assertTrue(switchMacro.body().contains("\"activeSourceId\":\"yahoo-macro-q2\""));

        HttpResponse<String> aiQuickSw = http.send(
                request("/api/external-sources/ai/switch")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"mode\":\"mock\",\"activeModelId\":\"dashscope-qwen-plus\"}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, aiQuickSw.statusCode(), aiQuickSw.body());
        assertTrue(aiQuickSw.body().contains("\"activeModelId\":\"dashscope-qwen-plus\""));
    }

    @Test
    void adminPortalMt5RestEndpointsWorkEndToEnd() throws Exception {
        // 1. Overview
        HttpResponse<String> ov = http.send(
                request("/api/mt5/overview").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, ov.statusCode(), ov.body());
        assertTrue(ov.body().contains("xau-trend-1001"));

        // 2. Create new strategy mapping
        String createBody = "{\"strategyId\":\"eurusd-test-3001\",\"name\":\"欧美测试EA\",\"magicNumber\":3001,\"symbol\":\"EURUSD\",\"desiredMode\":\"ON\",\"haltAutoPause\":true,\"alpharsixTimeframe\":\"M15\",\"allowedAlpharsixs\":[\"HIGH_VOL_TREND\"]}";
        HttpResponse<String> created = http.send(
                request("/api/mt5/strategies")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(createBody)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(201, created.statusCode(), created.body());
        assertTrue(created.body().contains("eurusd-test-3001"));

        // 3. Bridge heartbeat POST
        String hbBody = "{\"accountId\":\"DEMO_999\",\"login\":999,\"accountMode\":\"DEMO\",\"currency\":\"USD\",\"balance\":5000,\"equity\":5045,\"margin\":120,\"freeMargin\":4925,\"marginLevel\":4204.1,\"reportedModes\":{\"3001\":2},\"positions\":[{\"ticket\":777,\"magicNumber\":3001,\"symbol\":\"EURUSD\",\"side\":\"BUY\",\"volume\":0.1,\"openPrice\":1.0800,\"currentPrice\":1.0845,\"profit\":45.0,\"swap\":0,\"commission\":-0.7,\"pips\":45.0}]}";
        HttpResponse<String> hbResp = http.send(
                request("/api/mt5/bridge/heartbeat")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(hbBody)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, hbResp.statusCode(), hbResp.body());
        assertTrue(hbResp.body().contains("3001=1"), hbResp.body());
        var v2 = http.send(request("/api/mt5/bridge/heartbeat")
                .header("X-MT5-Control-Protocol", "2").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(hbBody)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, v2.statusCode(), v2.body());
        assertTrue(v2.body().startsWith("MR2|") && v2.body().endsWith("|END"), v2.body());
        var v3 = http.send(request("/api/mt5/bridge/heartbeat")
                .header("X-MT5-Control-Protocol", "3").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(hbBody)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, v3.statusCode(), v3.body());
        assertTrue(v3.body().startsWith("MR3|") && v3.body().endsWith("|END") && v3.body().contains("3001=1:0:0"), v3.body());

        // 4. Switch strategy mode via REST
        HttpResponse<String> swResp = http.send(
                request("/api/mt5/strategies/eurusd-test-3001/mode")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("{\"desiredMode\":\"OFF\",\"reason\":\"rest test\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, swResp.statusCode(), swResp.body());
        assertTrue(swResp.body().contains("\"effectiveMode\":\"OFF\""));

        // 5. MQL5 snippet & Audit log
        HttpResponse<String> snipResp = http.send(
                request("/api/mt5/mql5-snippet").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, snipResp.statusCode(), snipResp.body());
        assertTrue(snipResp.body().contains("AlpharsixSwitchClient.mqh"));

        HttpResponse<String> auditResp = http.send(
                request("/api/mt5/audit").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, auditResp.statusCode(), auditResp.body());
        assertTrue(auditResp.body().contains("STRATEGY_SWITCH"));

        // 6. Toggle mock simulator on & off
        HttpResponse<String> mockOn = http.send(
                request("/api/mt5/mock")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"enabled\":true}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, mockOn.statusCode(), mockOn.body());
        assertTrue(mockOn.body().contains("DEMO_MOCK_88001"));

        HttpResponse<String> mockOff = http.send(
                request("/api/mt5/mock")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"enabled\":false}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, mockOff.statusCode(), mockOff.body());
        assertTrue(mockOff.body().contains("\"mockEnabled\":false"));
        assertFalse(mockOff.body().contains("\"accountId\":\"DEMO_MOCK_88001\""));

        // 7. Delete created strategy
        HttpResponse<String> delResp = http.send(
                request("/api/mt5/strategies/eurusd-test-3001")
                        .DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, delResp.statusCode(), delResp.body());
        assertFalse(delResp.body().contains("eurusd-test-3001"));
    }

    @Test
    void adminPortalRestApiHandlesMt5BacktestLifecycleAndShieldSync() throws Exception {
        // 1. Agent heartbeat registers local MT5 experts
        String hbJson = "{\"agentId\":\"win-dev\",\"hostName\":\"WIN-PC\",\"discoveredExperts\":[\"GoldEA.ex5\"]}";
        HttpResponse<String> hbResp = http.send(
                request("/api/mt5/backtest/agent/heartbeat")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(hbJson))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, hbResp.statusCode(), hbResp.body());
        assertTrue(json(hbResp).path("ok").asBoolean());
        assertFalse(json(hbResp).has("data"));

        // 2. Manual upload via REST
        String b64 = Base64.getEncoder().encodeToString(SAMPLE_EN_HTML.getBytes(StandardCharsets.UTF_8));
        String impJson = "{\"name\":\"REST测试存档\",\"reportBase64\":\"" + b64 + "\",\"setContent\":\"InpStopLossPts=300\"}";
        HttpResponse<String> impResp = http.send(
                request("/api/mt5/backtest/archives/import")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(impJson))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(201, impResp.statusCode(), impResp.body());
        String archiveId = json(impResp).path("data").path("archiveId").asText();
        assertFalse(archiveId.isBlank(), impResp.body());
        var zip = http.send(request("/api/mt5/backtest/archives/" + archiveId + "/export").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, zip.statusCode());
        assertEquals("application/zip", zip.headers().firstValue("Content-Type").orElseThrow());
        assertEquals((byte) 'P', zip.body()[0]);
        assertEquals((byte) 'K', zip.body()[1]);

        // 3. AI review via REST
        HttpResponse<String> aiResp = http.send(
                request("/api/mt5/backtest/archives/" + archiveId + "/ai-review")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, aiResp.statusCode(), aiResp.body());
        assertTrue(aiResp.body().contains("overallGrade"));

        // 4. Sync AI alpharsix shield recommendation to /mt5-trading default strategy xau-trend-1001
        String syncJson = "{\"strategyId\":\"xau-trend-1001\",\"recommendedTimeframe\":\"H1\","
                + "\"recommendedAllowedAlpharsixs\":[\"HIGH_VOL_TREND\",\"NORMAL_MOMENTUM\"],"
                + "\"enableHaltAutoPause\":true,\"recommendedDailyLossUsd\":220,\"switchToAutoAlpharsix\":true}";
        HttpResponse<String> syncResp = http.send(
                request("/api/mt5/backtest/archives/" + archiveId + "/sync-alpharsix-shield")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(syncJson))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, syncResp.statusCode(), syncResp.body());
        assertTrue(syncResp.body().contains("AUTO_ALPHARSIX"));
    }

    @Test
    void validationCachingResilienceAndOpenApiWorkEndToEnd() throws Exception {
        // 1. Bean Validation (@Valid) on typed record DTO returns ErrorCode.VALIDATION_FAILED (10002) + traceId
        HttpResponse<String> invalidSwitch = http.send(
                request("/api/datasources/switch")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"sourceId\":\"\"}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(400, invalidSwitch.statusCode(), invalidSwitch.body());
        assertEquals(10002, json(invalidSwitch).path("code").asInt());
        assertFalse(json(invalidSwitch).path("traceId").asText().isBlank());

        HttpResponse<String> invalidDiag = http.send(
                request("/api/ai/diagnose")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"symbol\":\"\",\"timeframe\":\"\"}")).build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(400, invalidDiag.statusCode(), invalidDiag.body());
        assertEquals(10002, json(invalidDiag).path("code").asInt());

        // 2. Caffeine cache regions + cached SQL schema endpoint
        HttpResponse<String> schema1 = http.send(request("/api/system/schema").GET().build(), HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> schema2 = http.send(request("/api/system/schema").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, schema1.statusCode());
        assertEquals(200, schema2.statusCode());
        assertEquals(json(schema1).path("data").path("sql").asText(), json(schema2).path("data").path("sql").asText());

        HttpResponse<String> cachesResp = http.send(request("/actuator/caches").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, cachesResp.statusCode(), cachesResp.body());
        assertTrue(cachesResp.body().contains("systemMetadata"));
        assertTrue(cachesResp.body().contains("macroContext"));
        assertTrue(cachesResp.body().contains("calendarEvents"));

        // 3. Spring Boot Actuator health & SpringDoc OpenAPI 3.1 schema
        HttpResponse<String> healthResp = http.send(request("/actuator/health").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, healthResp.statusCode(), healthResp.body());
        assertTrue(healthResp.body().contains("\"status\":\"UP\""));

        HttpResponse<String> openApiResp = http.send(request("/v3/api-docs").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, openApiResp.statusCode());
        assertTrue(openApiResp.body().contains("Market Alpharsix Control Plane API"));
        assertTrue(openApiResp.body().contains("SwitchDataSourceRequest"));
    }

    @Test
    void notificationPersistenceAndIndicatorSaveGuardWorkEndToEnd() throws Exception {
        // 1. Save custom alert config and verify persistence metadata
        String alertPayload = """
                {
                  "alerts": {
                    "enabled": true,
                    "cooldownSec": 180,
                    "minSeverity": "MEDIUM",
                    "monitoredSymbols": ["XAUUSD", "EURUSD"],
                    "quietHoursEnabled": true,
                    "quietHoursStartBjt": 23,
                    "quietHoursEndBjt": 7,
                    "webhookEnabled": true,
                    "webhookUrl": "https://example.invalid/hook"
                  }
                }
                """;
        HttpResponse<String> saveAlertResp = http.send(
                request("/api/alerts/config")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(alertPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, saveAlertResp.statusCode(), saveAlertResp.body());
        JsonNode savedAlertData = json(saveAlertResp).path("data");
        assertEquals("OK", savedAlertData.path("persistence").path("healthStatus").asText());
        assertEquals("MEDIUM", savedAlertData.path("alerts").path("minSeverity").asText());

        // 2. Save indicator config WITHOUT alerts node — existing alerts MUST NOT be reset
        String indicatorWithoutAlerts = """
                {
                  "config": {
                    "enabled": true,
                    "ema": { "fastPeriod": 8, "midPeriod": 21, "slowPeriod": 55, "trendPeriod": 200 }
                  }
                }
                """;
        HttpResponse<String> saveIndResp = http.send(
                request("/api/indicators/config")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(indicatorWithoutAlerts))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, saveIndResp.statusCode(), saveIndResp.body());

        HttpResponse<String> afterIndResp = http.send(request("/api/alerts/config").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, afterIndResp.statusCode());
        JsonNode afterAlerts = json(afterIndResp).path("data").path("alerts");
        assertEquals("MEDIUM", afterAlerts.path("minSeverity").asText());
        assertEquals(180, afterAlerts.path("cooldownSec").asInt());
        assertTrue(afterAlerts.path("quietHoursEnabled").asBoolean());
        assertEquals("https://example.invalid/hook", afterAlerts.path("webhookUrl").asText());

        // 3. Create & mutate webhook channel, then rollback via ConfigHistory and verify ExternalDataSourceHub reloads memory
        String wh1 = """
                {
                  "id": "ops-ding",
                  "name": "Ops DingTalk V1",
                  "provider": "DINGTALK",
                  "enabled": true,
                  "url": "https://example.invalid/ding1",
                  "secret": "SEC_initial"
                }
                """;
        HttpResponse<String> createWh = http.send(
                request("/api/external-sources/webhooks/channels")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(wh1))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(201, createWh.statusCode(), createWh.body());
        assertEquals("OK", json(createWh).path("data").path("persistence").path("healthStatus").asText());

        String wh2 = """
                {
                  "id": "ops-ding",
                  "name": "Ops DingTalk V2",
                  "provider": "DINGTALK",
                  "enabled": false,
                  "url": "https://example.invalid/ding2"
                }
                """;
        HttpResponse<String> updateWh = http.send(
                request("/api/external-sources/webhooks/channels/ops-ding")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(wh2))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, updateWh.statusCode(), updateWh.body());

        HttpResponse<String> histResp = http.send(
                request("/api/system/config-history?configKey=external_sources").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, histResp.statusCode(), histResp.body());
        JsonNode snapshots = json(histResp).path("data").path("snapshots");
        assertTrue(snapshots.isArray() && !snapshots.isEmpty(), histResp.body());
        String latestSnapId = snapshots.get(0).path("snapshotId").asText();

        HttpResponse<String> rbResp = http.send(
                request("/api/system/config-history/rollback")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"snapshotId\":\"" + latestSnapId + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, rbResp.statusCode(), rbResp.body());

        HttpResponse<String> afterRbWh = http.send(request("/api/external-sources/webhooks").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, afterRbWh.statusCode());
        boolean foundV1 = false;
        for (JsonNode ch : json(afterRbWh).path("data").path("channels")) {
            if ("ops-ding".equals(ch.path("id").asText())) {
                assertEquals("Ops DingTalk V1", ch.path("name").asText());
                assertTrue(ch.path("enabled").asBoolean());
                foundV1 = true;
            }
        }
        assertTrue(foundV1, afterRbWh.body());
    }

    @Test
    void uiPreferencesPersistsYamlSnapshotsHistoryAndRollsBack() throws Exception {
        Path prefFile = ROOT.resolve("ui-preferences.yaml");
        Files.deleteIfExists(prefFile);

        HttpResponse<String> initial = http.send(
                request("/api/ui/preferences").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, initial.statusCode(), initial.body());
        assertFalse(json(initial).path("data").path("configured").asBoolean(), initial.body());

        String v1Body = """
                {
                  "favoriteMenus": ["/chart", "/dashboard", "/matrix?tab=matrix", "/chart", "/alerts?tab=history"]
                }
                """;
        HttpResponse<String> saveV1 = http.send(
                request("/api/ui/preferences")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(v1Body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, saveV1.statusCode(), saveV1.body());
        assertTrue(Files.isRegularFile(prefFile));
        JsonNode v1Data = json(saveV1).path("data");
        assertTrue(v1Data.path("saved").asBoolean());
        assertTrue(v1Data.path("configured").asBoolean());
        assertEquals(3, v1Data.path("favoriteMenus").size());
        assertEquals("/chart", v1Data.path("favoriteMenus").get(0).asText());
        assertEquals("/matrix?tab=matrix", v1Data.path("favoriteMenus").get(1).asText());
        assertEquals("/alerts?tab=history", v1Data.path("favoriteMenus").get(2).asText());

        String v2Body = """
                {
                  "favoriteMenus": ["/mt5-trading?tab=control"]
                }
                """;
        HttpResponse<String> saveV2 = http.send(
                request("/api/ui/preferences")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(v2Body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, saveV2.statusCode(), saveV2.body());
        assertEquals(1, json(saveV2).path("data").path("favoriteMenus").size());

        HttpResponse<String> hist = http.send(
                request("/api/system/config-history?configKey=ui_preferences").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, hist.statusCode(), hist.body());
        JsonNode snaps = json(hist).path("data").path("snapshots");
        assertTrue(snaps.isArray() && !snaps.isEmpty(), hist.body());
        String snapId = snaps.get(0).path("snapshotId").asText();

        HttpResponse<String> rollback = http.send(
                request("/api/system/config-history/rollback")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"snapshotId\":\"" + snapId + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, rollback.statusCode(), rollback.body());

        HttpResponse<String> afterRb = http.send(
                request("/api/ui/preferences").GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, afterRb.statusCode(), afterRb.body());
        assertEquals(3, json(afterRb).path("data").path("favoriteMenus").size(), afterRb.body());
        assertEquals("/chart", json(afterRb).path("data").path("favoriteMenus").get(0).asText());

        // Validation: reject invalid key without leading slash and reject >12 entries
        HttpResponse<String> invalidKey = http.send(
                request("/api/ui/preferences")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("{\"favoriteMenus\":[\"chart\"]}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(400, invalidKey.statusCode(), invalidKey.body());

        String thirteenItems = "{\"favoriteMenus\":["
                + java.util.stream.IntStream.rangeClosed(1, 13)
                        .mapToObj(i -> "\"/menu-" + i + "\"")
                        .collect(Collectors.joining(","))
                + "]}";
        HttpResponse<String> tooMany = http.send(
                request("/api/ui/preferences")
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(thirteenItems))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(400, tooMany.statusCode(), tooMany.body());
    }

    @Test
    void chartPreferencesPersistSeparatelyValidateAndRestoreFromHistory() throws Exception {
        Path file = ROOT.resolve("ui-preferences.yaml");
        Files.deleteIfExists(file);
        HttpResponse<String> chartOnly = putUiPreferences("""
                {"chartIndicators":{"overlays":{"ema":false,"boll":true},"subMode":"ATR","candleWindow":120}}
                """);
        assertEquals(200, chartOnly.statusCode(), chartOnly.body());
        JsonNode saved = json(chartOnly).path("data");
        assertFalse(saved.path("configured").asBoolean(true), chartOnly.body());
        assertTrue(saved.path("chartIndicatorsConfigured").asBoolean(), chartOnly.body());
        JsonNode firstChart = saved.path("chartIndicators");
        assertEquals(10, firstChart.path("overlays").size());
        assertFalse(firstChart.path("overlays").path("ema").asBoolean(true));
        assertTrue(firstChart.path("overlays").path("boll").asBoolean());
        assertEquals("ATR", firstChart.path("subMode").asText());
        assertEquals(120, firstChart.path("candleWindow").asInt());

        HttpResponse<String> favoriteOnly = putUiPreferences("{\"favoriteMenus\":[\"/matrix\"]}");
        assertEquals(200, favoriteOnly.statusCode(), favoriteOnly.body());
        assertEquals(firstChart, json(favoriteOnly).path("data").path("chartIndicators"));
        HttpResponse<String> chartUpdate = putUiPreferences("{\"chartIndicators\":{\"candleWindow\":0}}");
        assertEquals(200, chartUpdate.statusCode(), chartUpdate.body());
        var updated = json(chartUpdate).path("data");
        assertTrue(updated.path("configured").asBoolean());
        assertEquals("/matrix", updated.path("favoriteMenus").get(0).asText());
        assertEquals(0, updated.path("chartIndicators").path("candleWindow").asInt(-1));
        assertEquals("MACD", updated.path("chartIndicators").path("subMode").asText());

        String beforeInvalidUpdate = Files.readString(file);
        for (String invalid : List.of("{}", "[]", "{\"favoriteMenus\":null,\"chartIndicators\":null}",
                "{\"chartIndicators\":{\"overlays\":{\"bad\":true}}}",
                "{\"chartIndicators\":{\"overlays\":{\"ema\":\"false\"}}}",
                "{\"chartIndicators\":{\"subMode\":\"UNKNOWN\"}}",
                "{\"chartIndicators\":{\"candleWindow\":999}}",
                "{\"chartIndicators\":{\"candleWindow\":\"60\"}}",
                "{\"chartIndicators\":{\"candleWindow\":60.5}}")) {
            HttpResponse<String> bad = putUiPreferences(invalid);
            assertEquals(400, bad.statusCode(), bad.body());
            assertEquals(20002, json(bad).path("code").asInt(), bad.body());
        }
        assertEquals(beforeInvalidUpdate, Files.readString(file));

        HttpResponse<String> history = http.send(request("/api/system/config-history?configKey=ui_preferences")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, history.statusCode(), history.body());
        String snapId = json(history).path("data").path("snapshots").get(0).path("snapshotId").asText();
        HttpResponse<String> rollback = http.send(request("/api/system/config-history/rollback")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"snapshotId\":\"" + snapId + "\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, rollback.statusCode(), rollback.body());
        HttpResponse<String> read = http.send(request("/api/ui/preferences").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(firstChart, json(read).path("data").path("chartIndicators"), read.body());

        var favorites = http.sendAsync(uiPreferencesUpdate("{\"favoriteMenus\":[] ," +
                "\"chartIndicators\":null}"), HttpResponse.BodyHandlers.ofString());
        var chart = http.sendAsync(uiPreferencesUpdate("{\"chartIndicators\":{\"subMode\":\"KDJ\"}}"),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, favorites.get().statusCode());
        assertEquals(200, chart.get().statusCode());
        var both = json(http.send(request("/api/ui/preferences").GET().build(),
                HttpResponse.BodyHandlers.ofString())).path("data");
        assertTrue(both.path("configured").asBoolean());
        assertTrue(both.path("favoriteMenus").isEmpty());
        assertEquals("KDJ", both.path("chartIndicators").path("subMode").asText());
        assertEquals(60, both.path("chartIndicators").path("candleWindow").asInt());
    }

    private HttpResponse<String> putUiPreferences(String body) throws Exception {
        return http.send(uiPreferencesUpdate(body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest uiPreferencesUpdate(String body) {
        return request("/api/ui/preferences").header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build();
    }

}
