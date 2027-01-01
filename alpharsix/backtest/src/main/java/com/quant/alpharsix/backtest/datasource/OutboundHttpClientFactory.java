package com.quant.alpharsix.backtest.datasource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unified, hot-reloadable outbound HttpClient factory shared across K-line adapters,
 * MacroFactorService, EconomicCalendarService, and WebhookAlertNotifier.
 *
 * <p>Supports:
 * <ul>
 *   <li>Global proxy modes: {@code ENV} / {@code CUSTOM} / {@code DIRECT}</li>
 *   <li>Multi-node outbound proxy pool ({@code proxyPool}) with automatic node failover</li>
 *   <li>Per-source routing policy ({@code AUTO} / {@code DIRECT} / {@code PROXY}) so domestic
 *       direct-access feeds and local MT5 bridges bypass overseas proxies cleanly</li>
 * </ul>
 */
public final class OutboundHttpClientFactory {
    private static final Logger log = LoggerFactory.getLogger(OutboundHttpClientFactory.class);

    public static final String POLICY_AUTO = "AUTO";
    public static final String POLICY_DIRECT = "DIRECT";
    public static final String POLICY_PROXY = "PROXY";

    private static final class ProxySlot {
        final String url;
        final HttpClient client;
        volatile boolean healthy = true;
        volatile int consecutiveFailures = 0;
        volatile long lastCheckedUtcMs = 0L;
        volatile long lastLatencyMs = -1L;
        volatile String lastError = null;

        ProxySlot(String url, HttpClient client) {
            this.url = url;
            this.client = client;
        }

        void recordSuccess(long latencyMs) {
            this.healthy = true;
            this.consecutiveFailures = 0;
            this.lastCheckedUtcMs = System.currentTimeMillis();
            this.lastLatencyMs = latencyMs;
            this.lastError = null;
        }

        void recordFailure(long latencyMs, String error) {
            this.consecutiveFailures++;
            this.healthy = false;
            this.lastCheckedUtcMs = System.currentTimeMillis();
            this.lastLatencyMs = latencyMs;
            this.lastError = error;
        }

        Map<String, Object> toMap(boolean active) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("url", url);
            m.put("active", active);
            m.put("healthy", healthy);
            m.put("consecutiveFailures", consecutiveFailures);
            m.put("lastLatencyMs", lastLatencyMs >= 0 ? lastLatencyMs : null);
            m.put("lastCheckedUtcMs", lastCheckedUtcMs);
            m.put("lastCheckedUtcIso", lastCheckedUtcMs > 0 ? Instant.ofEpochMilli(lastCheckedUtcMs).toString() : null);
            m.put("lastError", lastError);
            return m;
        }
    }

    private volatile ExternalSourcesConfig.ProxyConfig config;
    private volatile HttpClient directClient;
    private volatile List<ProxySlot> proxySlots = List.of();
    private final AtomicInteger activeSlotIndex = new AtomicInteger(0);

    public OutboundHttpClientFactory() {
        this(ExternalSourcesConfig.ProxyConfig.defaults());
    }

    public OutboundHttpClientFactory(ExternalSourcesConfig.ProxyConfig initialConfig) {
        updateConfig(initialConfig);
    }

    public synchronized void updateConfig(ExternalSourcesConfig.ProxyConfig newConfig) {
        ExternalSourcesConfig.ProxyConfig cfg = (newConfig == null)
                ? ExternalSourcesConfig.ProxyConfig.defaults()
                : newConfig.copy();
        cfg.validateAndNormalize();

        Duration connectTimeout = Duration.ofSeconds(cfg.getConnectTimeoutSec());
        HttpClient direct = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        List<String> resolvedUrls = resolveProxyUrls(cfg);
        List<ProxySlot> slots = new ArrayList<>();
        for (String rawUrl : resolvedUrls) {
            HttpClient proxied = buildProxyClient(rawUrl, connectTimeout);
            if (proxied != null) {
                slots.add(new ProxySlot(rawUrl, proxied));
            }
        }

        this.config = cfg;
        this.directClient = direct;
        this.proxySlots = List.copyOf(slots);
        this.activeSlotIndex.set(0);
    }

    private static HttpClient buildProxyClient(String rawUrl, Duration connectTimeout) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(rawUrl.contains("://") ? rawUrl : "http://" + rawUrl);
            if (uri.getHost() != null && uri.getPort() > 0) {
                return HttpClient.newBuilder()
                        .connectTimeout(connectTimeout)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .proxy(ProxySelector.of(new InetSocketAddress(uri.getHost(), uri.getPort())))
                        .build();
            }
        } catch (Exception ex) {
            log.warn("Invalid outbound proxy configuration ignored (falling back without proxy): {}", ex.getMessage());
        }
        return null;
    }

    public ExternalSourcesConfig.ProxyConfig getConfig() {
        return config.copy();
    }

    public String getEffectiveProxyUrl() {
        List<ProxySlot> slots = this.proxySlots;
        if (slots.isEmpty()) {
            return "";
        }
        int idx = Math.floorMod(activeSlotIndex.get(), slots.size());
        return slots.get(idx).url;
    }

    public List<Map<String, Object>> getPoolStatus() {
        List<ProxySlot> slots = this.proxySlots;
        if (slots.isEmpty()) {
            return List.of();
        }
        int active = Math.floorMod(activeSlotIndex.get(), slots.size());
        List<Map<String, Object>> out = new ArrayList<>(slots.size());
        for (int i = 0; i < slots.size(); i++) {
            out.add(slots.get(i).toMap(i == active));
        }
        return out;
    }

    public HttpClient clientFor(URI uri) {
        return clientFor(uri, POLICY_AUTO);
    }

    public HttpClient clientFor(URI uri, String proxyPolicy) {
        if (uri == null || POLICY_DIRECT.equalsIgnoreCase(proxyPolicy) || shouldBypassProxy(uri.getHost())) {
            return directClient;
        }
        List<ProxySlot> slots = this.proxySlots;
        if (slots.isEmpty()) {
            return directClient;
        }
        int idx = Math.floorMod(activeSlotIndex.get(), slots.size());
        return slots.get(idx).client;
    }

    public HttpResponse<String> sendGet(String url, int timeoutSec, Map<String, String> headers)
            throws IOException, InterruptedException {
        return sendGet(url, timeoutSec, headers, POLICY_AUTO);
    }

    public HttpResponse<String> sendGet(String url, int timeoutSec, Map<String, String> headers, String proxyPolicy)
            throws IOException, InterruptedException {
        URI uri = URI.create(url);
        HttpRequest.Builder rb = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(Math.max(2, Math.min(60, timeoutSec))))
                .header("User-Agent", "Mozilla/5.0 (MarketAlpharsixControl/2.2)")
                .GET();
        if (headers != null) {
            headers.forEach(rb::header);
        }
        return sendWithFailover(uri, rb.build(), proxyPolicy);
    }

    public HttpResponse<String> sendPostJson(String url, String jsonBody, int timeoutSec, Map<String, String> headers)
            throws IOException, InterruptedException {
        return sendPostJson(url, jsonBody, timeoutSec, headers, POLICY_AUTO);
    }

    public HttpResponse<String> sendPostJson(
            String url,
            String jsonBody,
            int timeoutSec,
            Map<String, String> headers,
            String proxyPolicy
    ) throws IOException, InterruptedException {
        URI uri = URI.create(url);
        HttpRequest.Builder rb = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(Math.max(2, Math.min(60, timeoutSec))))
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("User-Agent", "Mozilla/5.0 (MarketAlpharsixControl/2.2)")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody == null ? "{}" : jsonBody, StandardCharsets.UTF_8));
        if (headers != null) {
            headers.forEach(rb::header);
        }
        return sendWithFailover(uri, rb.build(), proxyPolicy);
    }

    private HttpResponse<String> sendWithFailover(URI uri, HttpRequest request, String proxyPolicy)
            throws IOException, InterruptedException {
        String normPolicy = (proxyPolicy == null || proxyPolicy.isBlank())
                ? POLICY_AUTO : proxyPolicy.trim().toUpperCase(Locale.ROOT);
        List<ProxySlot> slots = this.proxySlots;
        boolean forceDirect = POLICY_DIRECT.equals(normPolicy)
                || (shouldBypassProxy(uri.getHost()) && !POLICY_PROXY.equals(normPolicy))
                || slots.isEmpty();
        if (forceDirect) {
            return directClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }

        ExternalSourcesConfig.ProxyConfig cfg = this.config;
        int startIdx = Math.floorMod(activeSlotIndex.get(), slots.size());
        int attempts = cfg.isAutoFailoverProxy() ? slots.size() : 1;
        IOException lastIoEx = null;
        HttpResponse<String> lastBadProxyResp = null;

        for (int offset = 0; offset < attempts; offset++) {
            int idx = (startIdx + offset) % slots.size();
            ProxySlot slot = slots.get(idx);
            long t0 = System.currentTimeMillis();
            try {
                HttpResponse<String> resp = slot.client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                long latency = System.currentTimeMillis() - t0;
                // HTTP 502 / 503 / 504 / 407 from proxy gateway can trigger failover to next proxy node
                if (attempts > 1 && (resp.statusCode() == 407 || resp.statusCode() == 502 || resp.statusCode() == 503 || resp.statusCode() == 504)) {
                    slot.recordFailure(latency, "HTTP " + resp.statusCode());
                    lastBadProxyResp = resp;
                    log.warn("Outbound proxy '{}' returned HTTP {} for {}; trying next proxy node",
                            slot.url, resp.statusCode(), uri.getHost());
                    continue;
                }
                slot.recordSuccess(latency);
                if (idx != startIdx) {
                    activeSlotIndex.set(idx);
                    log.info("Outbound proxy pool failed over: '{}' -> '{}' (latency={}ms)",
                            slots.get(startIdx).url, slot.url, latency);
                }
                return resp;
            } catch (IOException ex) {
                long latency = System.currentTimeMillis() - t0;
                slot.recordFailure(latency, ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
                lastIoEx = ex;
                if (offset + 1 < attempts) {
                    log.warn("Outbound proxy '{}' failed for {} ({}); failing over to next proxy node",
                            slot.url, uri.getHost(), slot.lastError);
                }
            }
        }

        if (cfg.isFallbackDirectOnProxyFailure() && !POLICY_PROXY.equals(normPolicy)) {
            log.warn("All {} proxy pool nodes failed for {}; attempting direct fallback", slots.size(), uri.getHost());
            return directClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        if (lastBadProxyResp != null) {
            return lastBadProxyResp;
        }
        throw lastIoEx != null ? lastIoEx : new IOException("All proxy nodes failed for " + uri);
    }

    public Map<String, Object> testConnectivity(String customTestUrl) {
        String targetUrl = (customTestUrl != null && !customTestUrl.isBlank())
                ? customTestUrl.trim()
                : config.getTestUrl();
        long t0 = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("testUrl", targetUrl);
        out.put("mode", config.getMode());
        String eff = getEffectiveProxyUrl();
        out.put("effectiveProxy", eff.isBlank() ? "(DIRECT)" : eff);

        List<ProxySlot> slots = this.proxySlots;
        List<Map<String, Object>> nodeResults = new ArrayList<>();
        if (!slots.isEmpty()) {
            URI uri = URI.create(targetUrl);
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(Math.min(12, config.getConnectTimeoutSec() + 2)))
                    .header("User-Agent", "Mozilla/5.0 (MarketAlpharsixControl/2.2)")
                    .GET()
                    .build();
            int firstHealthy = -1;
            int activeIdx = Math.floorMod(activeSlotIndex.get(), slots.size());
            for (int i = 0; i < slots.size(); i++) {
                ProxySlot slot = slots.get(i);
                long nt0 = System.currentTimeMillis();
                Map<String, Object> nr = new LinkedHashMap<>();
                nr.put("url", slot.url);
                try {
                    HttpResponse<String> resp = slot.client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    long lat = System.currentTimeMillis() - nt0;
                    boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 400;
                    if (ok) {
                        slot.recordSuccess(lat);
                        if (firstHealthy < 0) firstHealthy = i;
                    } else {
                        slot.recordFailure(lat, "HTTP " + resp.statusCode());
                    }
                    nr.put("ok", ok);
                    nr.put("httpStatus", resp.statusCode());
                    nr.put("latencyMs", lat);
                    nr.put("message", ok ? ("连通正常 (HTTP " + resp.statusCode() + ")") : ("HTTP " + resp.statusCode()));
                } catch (Exception ex) {
                    long lat = System.currentTimeMillis() - nt0;
                    String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                    slot.recordFailure(lat, msg);
                    nr.put("ok", false);
                    nr.put("httpStatus", -1);
                    nr.put("latencyMs", lat);
                    nr.put("message", msg);
                }
                nodeResults.add(nr);
            }
            if (firstHealthy >= 0 && config.isAutoFailoverProxy() && !slots.get(activeIdx).healthy) {
                activeSlotIndex.set(firstHealthy);
            }
            int finalActive = Math.floorMod(activeSlotIndex.get(), slots.size());
            Map<String, Object> chosen = nodeResults.get(finalActive);
            out.put("effectiveProxy", slots.get(finalActive).url);
            out.put("ok", chosen.get("ok"));
            out.put("httpStatus", chosen.get("httpStatus"));
            out.put("latencyMs", chosen.get("latencyMs"));
            out.put("message", chosen.get("message"));
            out.put("poolResults", nodeResults);
            return out;
        }

        try {
            HttpResponse<String> resp = sendGet(targetUrl, Math.min(12, config.getConnectTimeoutSec() + 2), Map.of(), POLICY_DIRECT);
            long latencyMs = System.currentTimeMillis() - t0;
            boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 400;
            out.put("ok", ok);
            out.put("httpStatus", resp.statusCode());
            out.put("latencyMs", latencyMs);
            out.put("message", ok ? ("直连正常 (HTTP " + resp.statusCode() + ")") : ("HTTP " + resp.statusCode()));
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("httpStatus", -1);
            out.put("latencyMs", System.currentTimeMillis() - t0);
            out.put("message", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        out.put("poolResults", List.of());
        return out;
    }

    private boolean shouldBypassProxy(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        String h = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "[::1]".equals(h)) {
            return true;
        }
        List<String> noProxy = config.getNoProxyHosts();
        if (noProxy != null) {
            for (String pattern : noProxy) {
                if (pattern == null || pattern.isBlank()) continue;
                String p = pattern.trim().toLowerCase(Locale.ROOT);
                if (p.equals(h) || (p.startsWith(".") && h.endsWith(p)) || h.endsWith("." + p)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> resolveProxyUrls(ExternalSourcesConfig.ProxyConfig cfg) {
        String mode = cfg.getMode();
        if ("DIRECT".equalsIgnoreCase(mode)) {
            return List.of();
        }
        List<String> urls = new ArrayList<>();
        if ("CUSTOM".equalsIgnoreCase(mode)) {
            if (cfg.getProxyUrl() != null && !cfg.getProxyUrl().isBlank()) {
                urls.add(cfg.getProxyUrl().trim());
            }
        } else {
            // ENV mode
            String env = firstNonBlank(
                    System.getenv("HTTPS_PROXY"),
                    System.getenv("https_proxy"),
                    System.getenv("HTTP_PROXY"),
                    System.getenv("http_proxy")
            );
            if (!env.isBlank()) {
                urls.add(env);
            }
        }
        // Append configured backup proxy pool nodes in priority order
        if (cfg.getProxyPool() != null) {
            for (String p : cfg.getProxyPool()) {
                if (p != null && !p.isBlank() && !urls.contains(p.trim())) {
                    urls.add(p.trim());
                }
            }
        }
        return urls;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}
