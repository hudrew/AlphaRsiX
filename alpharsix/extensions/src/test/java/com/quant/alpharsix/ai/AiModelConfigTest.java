package com.quant.alpharsix.ai;

import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiSecretStore;
import com.quant.alpharsix.ai.config.AiTaskType;
import com.quant.alpharsix.ai.config.LangChain4jModelFactory;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AiModelConfigTest {

    @Test
    void legacyYamlAutomaticallyMigratesToModelProfiles(@TempDir Path tempDir) throws Exception {
        Path legacyFile = tempDir.resolve("ai-advisor-default.yaml");
        Files.writeString(legacyFile, """
                mode: live
                provider: openai
                timeoutMs: 2500
                dashscope:
                  model: "qwen-max"
                  apiKeyEnv: "DASHSCOPE_API_KEY"
                  baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1"
                  temperature: 0.15
                openai:
                  model: "deepseek-reasoner"
                  apiKeyEnv: "DEEPSEEK_API_KEY"
                  baseUrl: "https://api.deepseek.com/v1"
                  temperature: 0.2
                ollama:
                  model: "qwen2.5:7b"
                  baseUrlEnv: "OLLAMA_BASE_URL"
                  defaultBaseUrl: "http://127.0.0.1:11434"
                  temperature: 0.1
                """, StandardCharsets.UTF_8);

        AiAdvisorConfig loaded = AiAdvisorConfig.loadYaml(legacyFile);
        assertEquals(3, loaded.getModels().size());
        assertEquals("openai-default", loaded.getActiveModelId());
        assertEquals("deepseek-reasoner", loaded.effectiveModelName(AiTaskType.ALPHARSIX_REVIEW));
        assertEquals("deepseek", loaded.resolveActiveModel().orElseThrow().getVendor());
        assertEquals("qwen-max", loaded.findModel("dashscope-qwen-plus").orElseThrow().getModelName());
        assertEquals("qwen2.5:7b", loaded.findModel("ollama-local").orElseThrow().getModelName());
    }

    @Test
    void secretStoreIsolatesPlaintextKeysFromSharedYaml(@TempDir Path tempDir) throws Exception {
        Path cfgPath = tempDir.resolve("ai-advisor-default.yaml");
        Path secretPath = AiSecretStore.defaultSecretPath(cfgPath);

        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.withRuntimeSecret("deepseek-chat", "sk-super-secret-value-9876");
        AiAdvisorConfig.saveYamlAtomic(cfgPath, cfg);
        AiSecretStore.saveAtomic(secretPath, Map.of("deepseek-chat", "sk-super-secret-value-9876"));

        String sharedYaml = Files.readString(cfgPath, StandardCharsets.UTF_8);
        assertFalse(sharedYaml.contains("sk-super-secret-value-9876"), "Plaintext API key must NEVER be written to shared YAML");
        assertTrue(Files.exists(secretPath));

        AiAdvisorConfig reloaded = AiAdvisorConfig.loadYaml(cfgPath);
        AiAdvisorConfig.ModelProfile ds = reloaded.findModel("deepseek-chat").orElseThrow();
        assertEquals("sk-super-secret-value-9876", reloaded.resolveApiKeyFor(ds));
        assertEquals("LOCAL_SECRET", reloaded.resolveApiKeySourceFor(ds));
        assertEquals("sk-s****9876", AiSecretStore.maskKey(reloaded.resolveApiKeyFor(ds)));
        assertFalse(AiSecretStore.sanitizeErrorMessage("Auth failed with sk-super-secret-value-9876", "sk-super-secret-value-9876")
                .contains("sk-super-secret-value-9876"));
    }

    @Test
    void taskRoutingAndCacheKeyIsolationWorkAcrossModels(@TempDir Path tempDir) {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        cfg.setMode("cache-only");
        cfg.setActiveModelId("dashscope-qwen-plus");
        cfg.setFallbackModelId("ollama-qwen25");
        cfg.getTaskRoutes().setSessionBriefingModelId("deepseek-chat");
        cfg.ensureNormalized();

        assertEquals("dashscope-qwen-plus", cfg.resolveModelForTask(AiTaskType.ALPHARSIX_REVIEW).orElseThrow().getId());
        assertEquals("dashscope-qwen-plus", cfg.resolveModelForTask(AiTaskType.NEWS_IMPACT).orElseThrow().getId());
        assertEquals("deepseek-chat", cfg.resolveModelForTask(AiTaskType.SESSION_BRIEFING).orElseThrow().getId());
        assertEquals("ollama-qwen25", cfg.resolveFallbackModel("dashscope-qwen-plus").orElseThrow().getId());

        // Switching model profile MUST yield different SHA-256 inputHash so caches never cross-contaminate
        MultiTimeframeSnapshot snap = sampleSnapshot();
        cfg.setCacheFilePath(tempDir.resolve("c1.jsonl").toString());
        String hash1;
        try (HybridAiAlpharsixAdvisor a1 = new HybridAiAlpharsixAdvisor(cfg)) {
            AiAlpharsixAssessment r1 = a1.assessAlpharsix(snap, Timeframe.M15, List.of());
            hash1 = r1.inputHash();
            assertEquals("qwen-plus", r1.model());
        }

        cfg.getTaskRoutes().setAlpharsixReviewModelId("deepseek-chat");
        cfg.ensureNormalized();
        String hash2;
        try (HybridAiAlpharsixAdvisor a2 = new HybridAiAlpharsixAdvisor(cfg)) {
            AiAlpharsixAssessment r2 = a2.assessAlpharsix(snap, Timeframe.M15, List.of());
            hash2 = r2.inputHash();
            assertEquals("deepseek-chat", r2.model());
        }
        assertNotEquals(hash1, hash2, "Different model profiles must produce isolated SHA-256 cache keys");
    }

    @Test
    void validationRejectsDuplicateIdsAndInvalidParams() {
        AiAdvisorConfig cfg = AiAdvisorConfig.defaults();
        AiAdvisorConfig.ModelProfile dup = AiAdvisorConfig.ModelProfile.of(
                "deepseek-chat", "Duplicate", "OPENAI_COMPATIBLE", "deepseek", true,
                "deepseek-chat", "https://api.deepseek.com/v1", "", "DEEPSEEK_API_KEY",
                0.1, null, 1024, 0, 0, "AUTO", ""
        );
        cfg.getModels().add(dup);
        assertThrows(IllegalArgumentException.class, cfg::ensureNormalized);

        AiAdvisorConfig.ModelProfile bad = AiAdvisorConfig.ModelProfile.of(
                "bad-temp", "Bad", "OPENAI_COMPATIBLE", "custom", true,
                "m1", "https://example.com/v1", "", "",
                2.5, null, 1024, 0, 0, "AUTO", ""
        );
        assertThrows(IllegalArgumentException.class, bad::validateAndNormalize);
    }

    @Test
    void offlineConnectionTestAndLocalStubModelDiscovery() throws Exception {
        // Missing key fast-fails cleanly without network
        AiAdvisorConfig.ModelProfile noKey = AiAdvisorConfig.ModelProfile.of(
                "no-key", "No Key", "OPENAI_COMPATIBLE", "openai", true,
                "gpt-4o-mini", "https://api.openai.com/v1", "", "NON_EXISTENT_ENV_KEY_XYZ",
                0.1, null, 512, 2000, 0, "AUTO", ""
        );
        LangChain4jModelFactory.ModelConnectionTestResult res = LangChain4jModelFactory.testModelConnection(noKey, "");
        assertFalse(res.ok());
        assertTrue(res.errorMessage().contains("API Key"));

        // Embedded local HTTP stub for OpenAI /models and Ollama /api/tags discovery
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/models", ex -> {
            byte[] body = "{\"data\":[{\"id\":\"deepseek-reasoner\"},{\"id\":\"deepseek-chat\"}]}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stub.createContext("/api/tags", ex -> {
            byte[] body = "{\"models\":[{\"name\":\"qwen2.5:14b\"},{\"name\":\"deepseek-r1:14b\"}]}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stub.start();
        try {
            int port = stub.getAddress().getPort();
            LangChain4jModelFactory.ModelDiscoveryResult openaiDisc = LangChain4jModelFactory.discoverRemoteModels(
                    "OPENAI_COMPATIBLE", "http://127.0.0.1:" + port + "/v1", "sk-test-token");
            assertTrue(openaiDisc.ok());
            assertEquals(List.of("deepseek-chat", "deepseek-reasoner"), openaiDisc.models());

            LangChain4jModelFactory.ModelDiscoveryResult ollamaDisc = LangChain4jModelFactory.discoverRemoteModels(
                    "OLLAMA", "http://127.0.0.1:" + port, "");
            assertTrue(ollamaDisc.ok());
            assertEquals(List.of("deepseek-r1:14b", "qwen2.5:14b"), ollamaDisc.models());
        } finally {
            stub.stop(0);
        }
    }

    private static MultiTimeframeSnapshot sampleSnapshot() {
        long ts = Instant.parse("2026-01-15T14:00:00Z").toEpochMilli();
        Map<Timeframe, TimeframeAlpharsixState> map = new EnumMap<>(Timeframe.class);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            map.put(tf, new TimeframeAlpharsixState(
                    tf, MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH, MarketAlpharsix.HIGH_VOL_TREND.defaultBias(),
                    0.60, true, true, ts - tf.durationMs(),
                    1.50, 0.80, 0.55, 0.85, 28.0, 38.0, 0.20, "ENTER"
            ));
        }
        return new MultiTimeframeSnapshot(
                "XAUUSD", ts, 2650.0, 1.5, false, null, map, 45, 50, 40, 45, "测试"
        );
    }
}
