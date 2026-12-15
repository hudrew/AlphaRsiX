package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.datasource.OutboundHttpClientFactory;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.spi.AlertNotifier;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optional real-time Webhook AlertNotifier SPI implementation (compatible with DingTalk, Feishu, Slack, Telegram bridges, or custom HTTP webhooks).
 * Deduplicates by channelId + alertId across live polling refreshes (using optional Redis HotStateStore with local fallback)
 * so the same alert is never pushed twice even across container restarts.
 */
public final class WebhookAlertNotifier implements AlertNotifier {
    private static final Logger log = LoggerFactory.getLogger(WebhookAlertNotifier.class);
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();
    private static final ZoneId BJT = ZoneId.of("Asia/Shanghai");
    private static final Set<String> DELIVERED_IDS = ConcurrentHashMap.newKeySet();
    public static final String REDIS_DEDUP_PREFIX = "alert:dedup:";
    private static final Duration DEDUP_TTL = Duration.ofHours(24);
    private static volatile HotStateStore dedupStore = HotStateStore.noop();

    public static void setDedupStore(HotStateStore store) {
        dedupStore = store != null ? store : HotStateStore.noop();
    }

    public static HotStateStore getDedupStore() {
        return dedupStore;
    }

    public static void clearLocalDedupCacheForTest() {
        DELIVERED_IDS.clear();
    }

    private final String channelId;
    private final String provider;
    private final String secret;
    private final String webhookUrl;
    private final long minAlertUtcMs;
    private final OutboundHttpClientFactory httpFactory;

    public WebhookAlertNotifier(String webhookUrl, long minAlertUtcMs) {
        this("legacy-default", "GENERIC", "", webhookUrl, minAlertUtcMs, new OutboundHttpClientFactory());
    }

    public WebhookAlertNotifier(String webhookUrl, long minAlertUtcMs, OutboundHttpClientFactory httpFactory) {
        this("legacy-default", "GENERIC", "", webhookUrl, minAlertUtcMs, httpFactory);
    }

    public WebhookAlertNotifier(
            String channelId,
            String provider,
            String secret,
            String webhookUrl,
            long minAlertUtcMs,
            OutboundHttpClientFactory httpFactory
    ) {
        this.channelId = (channelId == null || channelId.isBlank()) ? "default" : channelId.trim();
        this.provider = (provider == null || provider.isBlank()) ? "GENERIC" : provider.trim().toUpperCase(Locale.ROOT);
        this.secret = secret != null ? secret.trim() : "";
        this.webhookUrl = webhookUrl != null ? webhookUrl.trim() : "";
        this.minAlertUtcMs = minAlertUtcMs;
        this.httpFactory = httpFactory != null ? httpFactory : new OutboundHttpClientFactory();
    }

    /**
     * Checks whether external notification should be muted under configured BJT quiet hours.
     */
    public static boolean isMutedByQuietHours(long nowUtcMs, IndicatorConfig.AlertConfig alertCfg, String severity) {
        if (alertCfg == null || !alertCfg.isQuietHoursEnabled()) {
            return false;
        }
        if (alertCfg.isQuietHoursAllowHigh() && "HIGH".equalsIgnoreCase(severity)) {
            return false;
        }
        int hourBjt = Instant.ofEpochMilli(nowUtcMs).atZone(BJT).getHour();
        int start = alertCfg.getQuietHoursStartBjt();
        int end = alertCfg.getQuietHoursEndBjt();
        if (start == end) {
            return false;
        }
        if (start < end) {
            return hourBjt >= start && hourBjt < end;
        }
        // Overnight span, e.g. 23:00 -> 07:00
        return hourBjt >= start || hourBjt < end;
    }

    @Override
    public String notifierId() {
        return "WEBHOOK_ALERT_NOTIFIER";
    }

    @Override
    public void notifyAlert(AlertSignal signal) {
        if (webhookUrl.isEmpty() || signal == null) return;
        if (signal.utcTimestampMs() < minAlertUtcMs) return;
        if (!tryClaimDelivery(channelId, signal.alertId())) return;
        sendSync(signal);
    }

    /**
     * Claims a one-time delivery slot for {@code channelId + alertId} using optional shared HotStateStore (Redis SET NX EX),
     * falling back transparently to the bounded in-memory set when Redis is disabled or temporarily unavailable.
     */
    public static boolean tryClaimDelivery(String channelId, String alertId) {
        String dedupKey = channelId + "|" + alertId;
        HotStateStore store = dedupStore;
        if (store != null && store.isAvailable()) {
            try {
                Optional<Boolean> acquired = store.setIfAbsent(REDIS_DEDUP_PREFIX + dedupKey, "1", DEDUP_TTL);
                if (acquired.isPresent()) {
                    if (!acquired.get()) {
                        return false;
                    }
                    recordLocalDedup(dedupKey);
                    return true;
                }
            } catch (Exception ex) {
                log.debug("HotStateStore dedup failed, falling back to local set: {}", ex.getMessage());
            }
        }
        return recordLocalDedup(dedupKey);
    }

    private static boolean recordLocalDedup(String dedupKey) {
        if (!DELIVERED_IDS.add(dedupKey)) return false;
        if (DELIVERED_IDS.size() > 10_000) {
            DELIVERED_IDS.clear();
            DELIVERED_IDS.add(dedupKey);
        }
        return true;
    }

    public int sendSync(AlertSignal signal) {
        if (webhookUrl.isEmpty() || signal == null) return -1;
        String text = "[" + signal.severity() + "] " + signal.title() + " — " + signal.message();
        return sendRawMessage(webhookUrl, provider, signal.title(), text, secret, signal, httpFactory);
    }

    public static int sendChannelMessage(
            String targetUrl,
            String provider,
            String title,
            String text,
            String secret,
            OutboundHttpClientFactory httpFactory
    ) {
        return sendRawMessage(targetUrl, provider, title, text, secret, null, httpFactory);
    }

    private static int sendRawMessage(
            String targetUrl,
            String provider,
            String title,
            String text,
            String secret,
            Object extraAlert,
            OutboundHttpClientFactory factory
    ) {
        if (targetUrl == null || targetUrl.isBlank()) return -1;
        try {
            String prov = provider == null ? "GENERIC" : provider.trim().toUpperCase(Locale.ROOT);
            String finalUrl = targetUrl.trim();
            Map<String, Object> payload = new LinkedHashMap<>();

            if ("SMTP".equals(prov)) {
                return SimpleSmtpClient.send(finalUrl, secret, title, text);
            }

            if ("DINGTALK".equals(prov)) {
                if (secret != null && !secret.isBlank()) {
                    long ts = System.currentTimeMillis();
                    String toSign = ts + "\n" + secret.trim();
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec(secret.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                    String sign = URLEncoder.encode(Base64.getEncoder().encodeToString(
                            mac.doFinal(toSign.getBytes(StandardCharsets.UTF_8))), StandardCharsets.UTF_8);
                    finalUrl = finalUrl + (finalUrl.contains("?") ? "&" : "?") + "timestamp=" + ts + "&sign=" + sign;
                }
                payload.put("msgtype", "text");
                payload.put("text", Map.of("content", text));
            } else if ("FEISHU".equals(prov)) {
                if (secret != null && !secret.isBlank()) {
                    long ts = System.currentTimeMillis() / 1000L;
                    String toSign = ts + "\n" + secret.trim();
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec(toSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                    String sign = Base64.getEncoder().encodeToString(mac.doFinal(new byte[0]));
                    payload.put("timestamp", String.valueOf(ts));
                    payload.put("sign", sign);
                }
                payload.put("msg_type", "text");
                payload.put("content", Map.of("text", text));
            } else if ("WECOM".equals(prov)) {
                payload.put("msgtype", "text");
                payload.put("text", Map.of("content", text));
            } else if ("TELEGRAM".equals(prov)) {
                // Supports URL like https://api.telegram.org/bot<TOKEN>/sendMessage?chat_id=<ID>
                // OR https://api.telegram.org/bot<TOKEN>/sendMessage with chat_id provided in secret field
                String chatId = extractQueryParam(finalUrl, "chat_id");
                if (chatId.isEmpty() && secret != null && !secret.isBlank()) {
                    chatId = secret.trim();
                }
                if (finalUrl.contains("?")) {
                    finalUrl = finalUrl.substring(0, finalUrl.indexOf('?'));
                }
                if (!chatId.isEmpty()) {
                    payload.put("chat_id", chatId);
                }
                payload.put("text", text);
                payload.put("disable_web_page_preview", true);
            } else {
                payload.put("msgtype", "text");
                payload.put("msg_type", "text");
                payload.put("title", title == null ? "" : title);
                payload.put("text", Map.of("content", text));
                payload.put("content", Map.of("text", text));
                if (extraAlert != null) {
                    payload.put("alert", extraAlert);
                }
            }

            String body = JSON.writeValueAsString(payload);
            OutboundHttpClientFactory f = factory != null ? factory : new OutboundHttpClientFactory();
            // Domestic enterprise IM webhooks (DingTalk / Feishu / WeCom) always bypass overseas proxy
            String proxyPolicy = ("DINGTALK".equals(prov) || "FEISHU".equals(prov) || "WECOM".equals(prov))
                    ? OutboundHttpClientFactory.POLICY_DIRECT
                    : OutboundHttpClientFactory.POLICY_AUTO;
            HttpResponse<String> resp = f.sendPostJson(finalUrl, body, 6, Map.of(), proxyPolicy);
            return resp.statusCode();
        } catch (Exception ex) {
            log.warn("Webhook delivery failed ({}): {}", provider, ex.getMessage());
            return -1;
        }
    }

    private static String extractQueryParam(String url, String key) {
        try {
            String query = URI.create(url).getRawQuery();
            if (query == null || query.isBlank()) return "";
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && key.equalsIgnoreCase(pair.substring(0, eq))) {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8).trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }
}
