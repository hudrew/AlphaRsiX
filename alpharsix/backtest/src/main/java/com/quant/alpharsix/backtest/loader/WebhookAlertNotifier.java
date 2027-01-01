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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

/**
 * Optional real-time Webhook AlertNotifier SPI implementation (compatible with DingTalk, Feishu, Slack, Telegram bridges, or custom HTTP webhooks).
 * Deduplicates by channelId + alertId across live polling refreshes (using optional Redis HotStateStore with local fallback)
 * after successful delivery. In-flight claims are separate from the delivered marker.
 */
public final class WebhookAlertNotifier implements AlertNotifier {
    private static final Logger log = LoggerFactory.getLogger(WebhookAlertNotifier.class);
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();
    private static final ZoneId BJT = ZoneId.of("Asia/Shanghai");
    private static final Set<String> DELIVERED_IDS = ConcurrentHashMap.newKeySet();
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final Duration FLIGHT_TTL = Duration.ofSeconds(45);
    private static final String REDIS_FLIGHT_PREFIX = "alert:inflight:";
    private static final int MAX_ATTEMPTS = 2;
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
        deliverAlert(signal);
    }

    /**
     * Performs a bounded delivery attempt. Empty means skipped, not a success.
     * Shared completion is written only after the destination acknowledged the message.
     */
    public Optional<DeliveryResult> deliverAlert(AlertSignal signal) {
        return deliverAlert(signal, this::sendSync);
    }

    Optional<DeliveryResult> deliverAlert(AlertSignal signal, ToIntFunction<AlertSignal> transport) {
        if (webhookUrl.isEmpty() || signal == null || signal.utcTimestampMs() < minAlertUtcMs) return Optional.empty();
        String key = channelId + "|" + signal.alertId();
        if (DELIVERED_IDS.contains(key) || !IN_FLIGHT.add(key)) return Optional.empty();
        HotStateStore store = dedupStore;
        String lockKey = REDIS_FLIGHT_PREFIX + key;
        String owner = UUID.randomUUID().toString();
        boolean locked = false;
        try {
            if (store.isAvailable()) {
                try {
                    if (!store.tryLock(lockKey, owner, FLIGHT_TTL)) return Optional.empty();
                    locked = true;
                    if (store.get(REDIS_DEDUP_PREFIX + key).isPresent()) {
                        recordLocalDedup(key);
                        return Optional.empty();
                    }
                } catch (RuntimeException ex) {
                    log.debug("Shared webhook dedup unavailable: {}", ex.getClass().getSimpleName());
                }
            }

            int status = -1;
            int attempts = 0;
            do {
                ++attempts;
                status = transport.applyAsInt(signal);
                // Retry explicit upstream failures only. A transport timeout can follow provider acceptance,
                // and rate limits should not be retried immediately.
            } while (attempts < MAX_ATTEMPTS && status >= 500 && status < 600 && !Thread.currentThread().isInterrupted());
            boolean delivered = status >= 200 && status < 300;
            if (delivered) {
                recordLocalDedup(key);
                if (locked) {
                    try {
                        store.set(REDIS_DEDUP_PREFIX + key, "1", DEDUP_TTL);
                    } catch (RuntimeException ex) {
                        log.debug("Unable to persist webhook completion: {}", ex.getClass().getSimpleName());
                    }
                }
            } else {
                log.warn("Automatic webhook not acknowledged (provider={}, result={}, attempts={})", provider, status, attempts);
            }
            return Optional.of(new DeliveryResult(delivered, status, attempts));
        } finally {
            try {
                if (locked) store.unlock(lockKey, owner);
            } catch (RuntimeException ex) {
                log.debug("Unable to release webhook delivery claim: {}", ex.getClass().getSimpleName());
            } finally {
                IN_FLIGHT.remove(key);
            }
        }
    }

    public record DeliveryResult(boolean delivered, int status, int attempts) {}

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
            int status = resp.statusCode();
            if (status >= 200 && status < 300 && !providerAccepted(prov, resp.body())) return -2;
            return status;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return -1;
        } catch (Exception ex) {
            // Transport exception messages may contain token-bearing request URLs.
            log.warn("Webhook delivery failed ({}): {}", provider, ex.getClass().getSimpleName());
            return -1;
        }
    }

    static boolean providerAccepted(String provider, String body) {
        if (!Set.of("DINGTALK", "WECOM", "FEISHU", "TELEGRAM").contains(provider)) return true;
        try {
            var data = JSON.readTree(body);
            if (data == null || !data.isObject()) return false;
            if ("TELEGRAM".equals(provider)) return data.path("ok").isBoolean() && data.path("ok").booleanValue();
            var code = "FEISHU".equals(provider)
                    ? (data.has("code") ? data.path("code") : data.path("StatusCode")) : data.path("errcode");
            return code.isIntegralNumber() && code.canConvertToInt() && code.intValue() == 0;
        } catch (Exception malformed) {
            return false;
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
        } catch (Exception ex) {
            log.debug("Failed to parse query parameter '{}' from webhook URL: {}", key, ex.getClass().getSimpleName());
        }
        return "";
    }
}
