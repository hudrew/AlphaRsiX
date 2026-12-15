package com.quant.alpharsix.ai.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Factory creating LangChain4j ChatModel instances from ModelProfile configurations
 * (DashScope OpenAI-compatible, OpenAI/DeepSeek/OpenRouter/Custom OpenAI-compatible, or local Ollama),
 * plus on-demand connectivity probing and remote model catalog discovery.
 */
public final class LangChain4jModelFactory {
    private static final Logger log = LoggerFactory.getLogger(LangChain4jModelFactory.class);
    private static final ObjectMapper JSON_MAPPER = com.quant.alpharsix.ai.util.JsonYamlMappers.json();

    private LangChain4jModelFactory() {}

    public record ModelConnectionTestResult(
            boolean ok,
            String modelId,
            String protocol,
            String modelName,
            String endpoint,
            long latencyMs,
            boolean structuredOutputOk,
            String replyPreview,
            String errorMessage
    ) {}

    public record ModelDiscoveryResult(
            boolean ok,
            String protocol,
            String endpoint,
            long latencyMs,
            List<String> models,
            String errorMessage
    ) {}

    /**
     * Backward-compatible entry point creating the default ALPHARSIX_REVIEW ChatModel when mode == live.
     */
    public static Optional<ChatModel> createChatModel(AiAdvisorConfig cfg) {
        return createChatModel(cfg, AiTaskType.ALPHARSIX_REVIEW);
    }

    public static Optional<ChatModel> createChatModel(AiAdvisorConfig cfg, AiTaskType taskType) {
        if (cfg == null || !"live".equalsIgnoreCase(cfg.getMode())) {
            return Optional.empty();
        }
        return cfg.resolveModelForTask(taskType)
                .flatMap(profile -> createChatModelForProfile(cfg, profile, profile.effectiveTimeoutMs(cfg.getTimeoutMs())));
    }

    public static Optional<ChatModel> createChatModelForProfile(
            AiAdvisorConfig cfg,
            AiAdvisorConfig.ModelProfile profile,
            long timeoutMs
    ) {
        if (cfg == null || profile == null || !"live".equalsIgnoreCase(cfg.getMode()) || !profile.isEnabled()) {
            return Optional.empty();
        }
        String apiKey = cfg.resolveApiKeyFor(profile);
        return buildChatModel(profile, apiKey, timeoutMs);
    }

    private static final Counter INPUT_TOKENS = Metrics.counter("alpharsix.ai.tokens", "direction", "input");
    private static final Counter OUTPUT_TOKENS = Metrics.counter("alpharsix.ai.tokens", "direction", "output");
    private static final ChatModelListener TOKEN_METRICS = new ChatModelListener() {
        @Override
        public void onResponse(ChatModelResponseContext context) {
            var usage = context.chatResponse().tokenUsage();
            if (usage != null) {
                if (usage.inputTokenCount() != null && usage.inputTokenCount() > 0) {
                    INPUT_TOKENS.increment(usage.inputTokenCount());
                }
                if (usage.outputTokenCount() != null && usage.outputTokenCount() > 0) {
                    OUTPUT_TOKENS.increment(usage.outputTokenCount());
                }
            }
        }
    };

    /**
     * Builds a ChatModel directly from a ModelProfile and resolved API key regardless of global mode.
     * Used by both live inference and admin portal connectivity tests.
     */
    public static Optional<ChatModel> buildChatModel(
            AiAdvisorConfig.ModelProfile profile,
            String apiKey,
            long timeoutMs
    ) {
        if (profile == null) {
            return Optional.empty();
        }
        String protocol = profile.getProtocol() == null
                ? "OPENAI_COMPATIBLE" : profile.getProtocol().trim().toUpperCase(Locale.ROOT);
        String baseUrl = profile.resolveBaseUrl();
        if (baseUrl.isBlank() || profile.getModelName() == null || profile.getModelName().isBlank()) {
            return Optional.empty();
        }
        Duration timeout = Duration.ofMillis(Math.max(500L, timeoutMs));
        String cleanKey = apiKey == null ? "" : apiKey.trim();

        return switch (protocol) {
            case "DASHSCOPE", "OPENAI_COMPATIBLE" -> {
                if (cleanKey.isBlank()) {
                    log.warn("API key missing for AI model profile [{}] (env={}); falling back to deterministic/mock mode",
                            profile.getId(), profile.getApiKeyEnv());
                    yield Optional.empty();
                }
                OpenAiChatModel.OpenAiChatModelBuilder builder = OpenAiChatModel.builder()
                        .baseUrl(baseUrl)
                        .apiKey(cleanKey)
                        .modelName(profile.getModelName())
                        .temperature(profile.getTemperature())
                        .timeout(timeout)
                        .maxRetries(Math.max(0, profile.getMaxRetries()))
                        .listeners(List.of(TOKEN_METRICS));
                if (profile.getTopP() != null) {
                    builder.topP(profile.getTopP());
                }
                if (profile.getMaxTokens() != null && profile.getMaxTokens() > 0) {
                    builder.maxTokens(profile.getMaxTokens());
                }
                String fmt = profile.getResponseFormat() == null
                        ? "AUTO" : profile.getResponseFormat().trim().toUpperCase(Locale.ROOT);
                if ("JSON_OBJECT".equals(fmt)) {
                    builder.responseFormat("json_object");
                } else if ("JSON_SCHEMA".equals(fmt)) {
                    builder.strictJsonSchema(true);
                }
                yield Optional.of(builder.build());
            }
            case "OLLAMA" -> {
                OllamaChatModel.OllamaChatModelBuilder builder = OllamaChatModel.builder()
                        .baseUrl(baseUrl)
                        .modelName(profile.getModelName())
                        .temperature(profile.getTemperature())
                        .timeout(timeout)
                        .maxRetries(Math.max(0, profile.getMaxRetries()))
                        .listeners(List.of(TOKEN_METRICS));
                if (profile.getTopP() != null) {
                    builder.topP(profile.getTopP());
                }
                if (profile.getMaxTokens() != null && profile.getMaxTokens() > 0) {
                    builder.numPredict(profile.getMaxTokens());
                }
                yield Optional.of(builder.build());
            }
            default -> Optional.empty();
        };
    }

    /**
     * Tests real endpoint reachability, authentication, latency, and JSON output capability
     * using a tiny (~30 token) synthetic probe prompt. Never leaks API keys in errors.
     */
    public static ModelConnectionTestResult testModelConnection(
            AiAdvisorConfig.ModelProfile profile,
            String resolvedApiKey
    ) {
        if (profile == null) {
            return new ModelConnectionTestResult(false, "", "", "", "", 0L, false, "", "模型配置不能为空");
        }
        try {
            profile.validateAndNormalize();
        } catch (IllegalArgumentException ex) {
            return new ModelConnectionTestResult(
                    false,
                    profile.getId() != null ? profile.getId() : "",
                    profile.getProtocol() != null ? profile.getProtocol() : "",
                    profile.getModelName() != null ? profile.getModelName() : "",
                    profile.resolveBaseUrl(),
                    0L,
                    false,
                    "",
                    ex.getMessage()
            );
        }

        String endpoint = profile.resolveBaseUrl();
        String protocol = profile.getProtocol();
        String cleanKey = resolvedApiKey == null ? "" : resolvedApiKey.trim();

        if (!"OLLAMA".equalsIgnoreCase(protocol) && cleanKey.isBlank()) {
            String hint = (profile.getApiKeyEnv() != null && !profile.getApiKeyEnv().isBlank())
                    ? "未检测到 API Key：请配置环境变量 " + profile.getApiKeyEnv() + " 或在表单中录入本地密钥"
                    : "未检测到 API Key：请在表单中录入本地密钥或指定环境变量名";
            return new ModelConnectionTestResult(
                    false, profile.getId(), protocol, profile.getModelName(), endpoint, 0L, false, "", hint);
        }

        long testTimeoutMs = Math.max(4_000L, Math.min(20_000L, profile.effectiveTimeoutMs(10_000L)));
        Optional<ChatModel> opt = buildChatModel(profile, cleanKey, testTimeoutMs);
        if (opt.isEmpty()) {
            return new ModelConnectionTestResult(
                    false, profile.getId(), protocol, profile.getModelName(), endpoint, 0L, false, "",
                    "无法构造模型客户端，请检查协议、Endpoint 与模型名称");
        }

        long startNs = System.nanoTime();
        try {
            String probePrompt = "Reply ONLY with a compact valid JSON object and nothing else: {\"status\":\"OK\",\"echo\":\"alpharsix-ai\"}";
            String rawReply = opt.get().chat(probePrompt);
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String reply = rawReply == null ? "" : rawReply.trim();
            boolean structuredOk = isLikelyJsonObject(reply);
            String preview = reply.length() > 160 ? reply.substring(0, 160) + "..." : reply;
            return new ModelConnectionTestResult(
                    !reply.isBlank(),
                    profile.getId(),
                    protocol,
                    profile.getModelName(),
                    endpoint,
                    latencyMs,
                    structuredOk,
                    preview,
                    reply.isBlank() ? "模型返回空响应" : ""
            );
        } catch (Exception ex) {
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String safeErr = AiSecretStore.sanitizeErrorMessage(
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(),
                    cleanKey
            );
            return new ModelConnectionTestResult(
                    false, profile.getId(), protocol, profile.getModelName(), endpoint, latencyMs, false, "", safeErr);
        }
    }

    /**
     * Discovers available model IDs from an OpenAI-compatible GET /models endpoint
     * or Ollama GET /api/tags endpoint.
     */
    public static ModelDiscoveryResult discoverRemoteModels(
            String protocol,
            String baseUrl,
            String resolvedApiKey
    ) {
        String proto = (protocol == null || protocol.isBlank())
                ? "OPENAI_COMPATIBLE" : protocol.trim().toUpperCase(Locale.ROOT);
        String cleanUrl = baseUrl == null ? "" : baseUrl.trim();
        while (cleanUrl.endsWith("/") && cleanUrl.length() > 8) {
            cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 1);
        }
        if (cleanUrl.isBlank() || (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://"))) {
            return new ModelDiscoveryResult(false, proto, cleanUrl, 0L, List.of(), "请先填写有效的 http(s):// Endpoint 地址");
        }
        String cleanKey = resolvedApiKey == null ? "" : resolvedApiKey.trim();
        String targetUrl = "OLLAMA".equals(proto) ? (cleanUrl + "/api/tags") : (cleanUrl + "/models");

        long startNs = System.nanoTime();
        try {
            HttpClient client = buildHttpClient(cleanUrl);
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(targetUrl))
                    .timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/json")
                    .GET();
            if (!"OLLAMA".equals(proto) && !cleanKey.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + cleanKey);
            }
            HttpResponse<String> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;

            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String snippet = resp.body() == null ? "" : resp.body().trim();
                if (snippet.length() > 160) snippet = snippet.substring(0, 160) + "...";
                return new ModelDiscoveryResult(
                        false, proto, targetUrl, latencyMs, List.of(),
                        AiSecretStore.sanitizeErrorMessage("HTTP " + resp.statusCode() + ": " + snippet, cleanKey)
                );
            }

            JsonNode root = JSON_MAPPER.readTree(resp.body());
            Set<String> names = new LinkedHashSet<>();
            if ("OLLAMA".equals(proto)) {
                JsonNode arr = root.path("models");
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        String name = n.path("name").asText("").trim();
                        if (!name.isBlank()) names.add(name);
                    }
                }
            } else {
                JsonNode arr = root.path("data");
                if (!arr.isArray()) {
                    arr = root.path("models");
                }
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        String id = n.path("id").asText("").trim();
                        if (id.isBlank()) id = n.path("name").asText("").trim();
                        if (!id.isBlank()) names.add(id);
                    }
                }
            }
            List<String> sorted = new ArrayList<>(names);
            Collections.sort(sorted);
            if (sorted.size() > 250) {
                sorted = sorted.subList(0, 250);
            }
            return new ModelDiscoveryResult(true, proto, targetUrl, latencyMs, sorted, "");
        } catch (Exception ex) {
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String err = AiSecretStore.sanitizeErrorMessage(
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName(),
                    cleanKey
            );
            return new ModelDiscoveryResult(false, proto, targetUrl, latencyMs, List.of(), err);
        }
    }

    private static boolean isLikelyJsonObject(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String candidate = text.trim();
        if (candidate.startsWith("```")) {
            int firstNl = candidate.indexOf('\n');
            int lastFence = candidate.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                candidate = candidate.substring(firstNl + 1, lastFence).trim();
            }
        }
        int start = candidate.indexOf('{');
        int end = candidate.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return false;
        }
        try {
            JsonNode node = JSON_MAPPER.readTree(candidate.substring(start, end + 1));
            return node != null && node.isObject();
        } catch (Exception e) {
            return false;
        }
    }

    private static HttpClient buildHttpClient(String targetUrl) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL);
        // Bypass proxy for localhost/127.0.0.1 endpoints (e.g. local Ollama / vLLM)
        String lower = targetUrl.toLowerCase(Locale.ROOT);
        if (!lower.contains("://127.0.0.1") && !lower.contains("://localhost") && !lower.contains("://host.docker.internal")) {
            String proxy = firstNonBlank(System.getenv("HTTPS_PROXY"), System.getenv("https_proxy"),
                    System.getenv("HTTP_PROXY"), System.getenv("http_proxy"));
            if (proxy != null) {
                try {
                    URI pUri = URI.create(proxy.contains("://") ? proxy : "http://" + proxy);
                    if (pUri.getHost() != null && pUri.getPort() > 0) {
                        builder.proxy(ProxySelector.of(new InetSocketAddress(pUri.getHost(), pUri.getPort())));
                    }
                } catch (Exception ignored) {
                    // Fallback to direct connection if proxy env is malformed
                }
            }
        }
        return builder.build();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return null;
    }
}
