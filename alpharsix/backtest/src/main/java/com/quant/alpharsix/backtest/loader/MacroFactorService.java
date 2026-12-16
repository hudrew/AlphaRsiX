package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.datasource.OutboundHttpClientFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Isolated Cross-Asset Safe-Haven & Macro Factor Monitor (DXY / US10Y / VIX / WTI / GC=F).
 * - Strictly isolated from the core 8-TF alpharsix engine & main symbol live sync (never blocks or breaks core flow)
 * - Uses independent 180s TTL memory + disk cache (output/macro_context.json)
 * - Graceful stale fallback on network timeout or Yahoo HTTP 429
 */
public final class MacroFactorService {
    private static final Logger log = LoggerFactory.getLogger(MacroFactorService.class);
    private static final ObjectMapper MAPPER = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();
    private static final long DEFAULT_TTL_MS = 180_000L;

    private record FactorDef(String code, String name, String yahooSymbol, String unit, int decimals) {}

    private static final List<FactorDef> FACTORS = List.of(
            new FactorDef("DXY", "美元指数", "DX-Y.NYB", "", 3),
            new FactorDef("US10Y", "美债10Y收益率", "^TNX", "%", 3),
            new FactorDef("VIX", "恐慌指数 VIX", "^VIX", "", 2),
            new FactorDef("WTI", "WTI 原油", "CL=F", "USD", 2),
            new FactorDef("GOLD_REF", "COMEX 黄金参考", "GC=F", "USD", 2)
    );

    private static final Map<String, String> EASTMONEY_FACTOR_MAP = Map.of(
            "DXY", "100.UDI",
            "US10Y", "171.US10Y",
            "WTI", "102.CL00Y",
            "GOLD_REF", "101.GC00Y",
            "VIX", "100.VIX"
    );

    private final Path cacheFilePath;
    private final MacroSensitivity sensitivity;
    private final OutboundHttpClientFactory httpFactory;
    private final Supplier<ExternalSourcesConfig> configSupplier;
    private volatile BiConsumer<String, String> autoSwitchCallback;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile Map<String, Object> cachedSnapshot;
    private volatile long lastFetchedUtcMs = 0L;

    public MacroFactorService(Path outputDir) {
        this(outputDir, new OutboundHttpClientFactory(), ExternalSourcesConfig::builtInDefaults, null);
    }

    public MacroFactorService(
            Path outputDir,
            OutboundHttpClientFactory httpFactory,
            Supplier<ExternalSourcesConfig> configSupplier,
            BiConsumer<String, String> autoSwitchCallback
    ) {
        this(outputDir, httpFactory, configSupplier, autoSwitchCallback, null);
    }

    public MacroFactorService(Path outputDir, OutboundHttpClientFactory httpFactory,
                              Supplier<ExternalSourcesConfig> configSupplier,
                              BiConsumer<String, String> autoSwitchCallback, Path sensitivityYaml) {
        this.sensitivity = MacroSensitivity.load(sensitivityYaml);
        this.cacheFilePath = outputDir.resolve("macro_context.json");
        this.httpFactory = httpFactory != null ? httpFactory : new OutboundHttpClientFactory();
        this.configSupplier = configSupplier != null ? configSupplier : ExternalSourcesConfig::builtInDefaults;
        this.autoSwitchCallback = autoSwitchCallback;
        loadDiskCacheQuietly();
    }

    public void setAutoSwitchCallback(BiConsumer<String, String> callback) {
        this.autoSwitchCallback = callback;
    }

    /** Read the last usable snapshot without HTTP, disk writes or provider failover. */
    public Map<String, Object> peekCachedContext() {
        var current = cachedSnapshot;
        long ttlMs = Math.max(15_000L, configSupplier.get().getMacro().getCacheTtlSec() * 1000L);
        return current != null && System.currentTimeMillis() - lastFetchedUtcMs < ttlMs
                ? current : Map.of();
    }

    public Map<String, Object> getContext(boolean forceRefresh) {
        ExternalSourcesConfig extCfg = configSupplier.get();
        long ttlMs = Math.max(15_000L, extCfg.getMacro().getCacheTtlSec() * 1000L);
        long now = System.currentTimeMillis();
        Map<String, Object> current = this.cachedSnapshot;
        if (!forceRefresh && current != null && (now - lastFetchedUtcMs) < ttlMs) {
            return current;
        }
        if (!refreshLock.tryLock()) {
            return current != null ? markStale(current, "刷新进行中，暂返回缓存") : emptyFallback("初始化中");
        }
        try {
            now = System.currentTimeMillis();
            if (!forceRefresh && this.cachedSnapshot != null && (now - lastFetchedUtcMs) < ttlMs) {
                return this.cachedSnapshot;
            }
            Map<String, Object> fresh = fetchAllFactorsWithFailover(extCfg);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) fresh.get("factors");
            long okCount = items == null ? 0L : items.stream().filter(m -> Boolean.TRUE.equals(m.get("ok"))).count();
            if (okCount > 0) {
                this.cachedSnapshot = fresh;
                this.lastFetchedUtcMs = System.currentTimeMillis();
                saveDiskCacheQuietly(fresh);
                return fresh;
            }
            if (this.cachedSnapshot != null) {
                return markStale(this.cachedSnapshot, "公网拉取暂不可用，已降级返回上次缓存");
            }
            return fresh;
        } finally {
            refreshLock.unlock();
        }
    }

    public Map<String, Object> probeSource(ExternalSourcesConfig.MacroSourceEntry source, String apiKey) {
        long t0 = System.currentTimeMillis();
        FactorDef probeDef = FACTORS.get(FACTORS.size() - 1); // GOLD_REF (GC=F)
        Map<String, Object> res = fetchSingleFactor(probeDef, source, apiKey);
        long latency = System.currentTimeMillis() - t0;
        boolean ok = Boolean.TRUE.equals(res.get("ok"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sourceId", source.getId());
        out.put("name", source.getName());
        out.put("ok", ok);
        out.put("latencyMs", latency);
        out.put("probeFactor", probeDef.code());
        out.put("price", res.get("price"));
        out.put("message", ok
                ? ("正常 (" + probeDef.code() + " @ " + res.get("price") + ")")
                : String.valueOf(res.getOrDefault("error", "探测失败")));
        return out;
    }

    private Map<String, Object> fetchAllFactorsWithFailover(ExternalSourcesConfig extCfg) {
        ExternalSourcesConfig.MacroSourcesConfig mcfg = extCfg.getMacro();
        ExternalSourcesConfig.MacroSourceEntry primary = mcfg.findSource(mcfg.getActiveSourceId());
        if (primary == null && !mcfg.getSources().isEmpty()) {
            primary = mcfg.getSources().get(0);
        }
        if (primary == null) {
            return emptyFallback("未配置宏观数据源");
        }

        long started = System.currentTimeMillis();
        String primaryId = primary.getId();
        var byCode = fetchFactors(extCfg, primary, FACTORS);
        boolean primaryDown = byCode.values().stream().noneMatch(MacroFactorService::usable);
        ExternalSourcesConfig.MacroSourceEntry switchedTo = null;
        boolean failover = false;
        if (mcfg.isAutoSwitchEnabled()) {
            var backups = mcfg.getSources().stream().filter(ExternalSourcesConfig.MacroSourceEntry::isEnabled)
                    .filter(source -> !source.getId().equalsIgnoreCase(primaryId))
                    .sorted(Comparator.comparingInt(ExternalSourcesConfig.MacroSourceEntry::getPriority)).toList();
            for (var backup : backups) {
                var missing = FACTORS.stream().filter(def -> !usable(byCode.get(def.code()))).toList();
                if (missing.isEmpty()) break;
                var replacements = fetchFactors(extCfg, backup, missing);
                if (replacements.values().stream().noneMatch(MacroFactorService::usable)) continue;
                replacements.forEach((code, item) -> {
                    if (usable(item)) byCode.put(code, item);
                });
                failover = true;
                if (primaryDown && switchedTo == null) switchedTo = backup;
            }
        }
        if (switchedTo != null && autoSwitchCallback != null) {
            try {
                autoSwitchCallback.accept(switchedTo.getId(), "Primary macro source failed all factors: " + primaryId);
            } catch (Exception ex) {
                log.warn("Failed to persist macro source failover");
            }
        }
        return snapshot(primary, switchedTo, byCode, failover, started);
    }

    private Map<String, Map<String, Object>> fetchFactors(ExternalSourcesConfig cfg,
            ExternalSourcesConfig.MacroSourceEntry source, List<FactorDef> definitions) {
        String key = cfg.resolveSecret("macro:" + source.getId(), source.getApiKeyEnv());
        var result = new LinkedHashMap<String, Map<String, Object>>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = definitions.stream().map(def ->
                    CompletableFuture.supplyAsync(() -> fetchSingleFactor(def, source, key), pool)).toList();
            for (var future : futures) {
                var item = future.join();
                item.put("sourceId", source.getId());
                item.put("sourceName", source.getName());
                if (!usable(item)) item.put("ok", false);
                result.put(String.valueOf(item.get("code")), item);
            }
        }
        return result;
    }

    private Map<String, Object> snapshot(ExternalSourcesConfig.MacroSourceEntry primary,
            ExternalSourcesConfig.MacroSourceEntry switchedTo, Map<String, Map<String, Object>> factors,
            boolean failover, long started) {
        var effective = switchedTo == null ? primary : switchedTo;
        var out = new LinkedHashMap<>(evaluateSafeHavenAlpharsix(factors));
        out.put("sourceId", effective.getId());
        out.put("sourceName", effective.getName());
        out.put("updatedAtUtcMs", System.currentTimeMillis());
        out.put("updatedAtIso", Instant.now().toString());
        out.put("elapsedMs", System.currentTimeMillis() - started);
        out.put("stale", false);
        out.put("staleReason", "");
        out.put("factors", List.copyOf(factors.values()));
        out.put("failoverOccurred", failover);
        if (switchedTo != null) {
            out.put("switchedFrom", primary.getId());
            out.put("switchedTo", switchedTo.getId());
        }
        return appendBiases(out);
    }

    private Map<String, Object> appendBiases(Map<String, Object> out) {
        var biases = new LinkedHashMap<String, SymbolMacroBias>();
        for (String symbol : sensitivity.symbols()) biases.put(symbol, evaluateSymbolMacroBias(symbol, out));
        out.put("symbolMacroBias", biases);
        return out;
    }

    public record SymbolMacroBias(String bias, double score, List<String> usedFactors, List<String> missingFactors) {}

    public SymbolMacroBias evaluateSymbolMacroBias(String symbol, Map<String, Object> macroCtx) {
        return sensitivity.evaluate(symbol, macroCtx);
    }

    private Map<String, Object> fetchSingleFactor(
            FactorDef def,
            ExternalSourcesConfig.MacroSourceEntry source,
            String apiKey
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        String mappedSymbol = source.getFactorSymbolOverrides().getOrDefault(def.code(), def.yahooSymbol());
        m.put("code", def.code());
        m.put("name", def.name());
        m.put("yahooSymbol", mappedSymbol);
        m.put("unit", def.unit());
        m.put("decimals", def.decimals());
        try {
            if ("EASTMONEY".equalsIgnoreCase(source.getType())) {
                return fetchEastMoneyFactor(def, source, m);
            }
            String base = source.getBaseUrl().isBlank() ? "https://query1.finance.yahoo.com" : source.getBaseUrl();
            String url;
            if ("CUSTOM_HTTP".equalsIgnoreCase(source.getType())) {
                if (base.contains("{symbol}") || base.contains("{code}")) {
                    url = base.replace("{symbol}", mappedSymbol.replace("^", "%5E"))
                            .replace("{code}", def.code());
                } else {
                    String sep = base.contains("?") ? "&" : "?";
                    url = base + sep + "code=" + def.code() + "&symbol=" + mappedSymbol.replace("^", "%5E");
                }
            } else {
                url = base + "/v8/finance/chart/"
                        + mappedSymbol.replace("^", "%5E")
                        + "?range=5d&interval=15m";
            }
            Map<String, String> headers = new LinkedHashMap<>();
            if (apiKey != null && !apiKey.isBlank()) {
                headers.put("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = httpFactory.sendGet(url, source.getTimeoutSec(), headers, source.getProxyPolicy());
            if (resp.statusCode() != 200) {
                m.put("ok", false);
                m.put("error", "HTTP " + resp.statusCode());
                return m;
            }
            JsonNode root = MAPPER.readTree(resp.body());

            // Support simple flat JSON {price, prevClose, change1hPct} for CUSTOM_HTTP endpoints
            if (root.has("price") && root.path("price").isNumber()) {
                double last = root.path("price").asDouble();
                double prevClose = root.path("prevClose").asDouble(last);
                if (!Double.isFinite(last) || last <= 0.0) {
                    m.put("ok", false);
                    m.put("error", "Invalid custom price");
                    return m;
                }
                double changeDayPct = prevClose > 0 ? ((last - prevClose) / prevClose) * 100.0 : 0.0;
                double change1hPct = root.path("change1hPct").asDouble(changeDayPct);
                m.put("ok", true);
                m.put("price", round(last, def.decimals()));
                m.put("prevClose", round(prevClose, def.decimals()));
                m.put("changeAbs", round(last - prevClose, def.decimals()));
                m.put("changePct", round(changeDayPct, 2));
                m.put("change1hPct", round(change1hPct, 2));
                m.put("trend", change1hPct > 0.08 ? "UP" : change1hPct < -0.08 ? "DOWN" : "FLAT");
                return m;
            }

            JsonNode res = root.path("chart").path("result").get(0);
            if (res == null || res.isMissingNode()) {
                m.put("ok", false);
                m.put("error", "Empty chart result");
                return m;
            }
            JsonNode meta = res.path("meta");
            JsonNode closes = res.path("indicators").path("quote").get(0).path("close");
            List<Double> validCloses = new ArrayList<>();
            for (int i = 0; i < closes.size(); i++) {
                if (!closes.get(i).isNull()) {
                    double v = closes.get(i).asDouble();
                    if (Double.isFinite(v) && v > 0.0) {
                        validCloses.add(v);
                    }
                }
            }
            if (validCloses.isEmpty()) {
                m.put("ok", false);
                m.put("error", "No valid close values");
                return m;
            }
            double last = validCloses.get(validCloses.size() - 1);
            double prevClose = meta.path("chartPreviousClose").asDouble(validCloses.get(0));
            if (!Double.isFinite(prevClose) || prevClose <= 0.0) {
                prevClose = validCloses.get(0);
            }
            // Yahoo ^TNX is normally ~4.2 (percentage points), normalize if quoted x10
            if ("US10Y".equals(def.code()) && last > 20.0) {
                last /= 10.0;
                prevClose /= 10.0;
            }
            int idx1h = Math.max(0, validCloses.size() - 5);
            double ref1h = validCloses.get(idx1h);
            if ("US10Y".equals(def.code()) && ref1h > 20.0) {
                ref1h /= 10.0;
            }

            double changeDayPct = ((last - prevClose) / prevClose) * 100.0;
            double change1hPct = ((last - ref1h) / ref1h) * 100.0;
            double changeDayAbs = last - prevClose;

            m.put("ok", true);
            m.put("price", round(last, def.decimals()));
            m.put("prevClose", round(prevClose, def.decimals()));
            m.put("changeAbs", round(changeDayAbs, def.decimals()));
            m.put("changePct", round(changeDayPct, 2));
            m.put("change1hPct", round(change1hPct, 2));
            m.put("trend", change1hPct > 0.08 ? "UP" : change1hPct < -0.08 ? "DOWN" : "FLAT");
        } catch (Exception ex) {
            m.put("ok", false);
            m.put("error", ex.getMessage());
        }
        return m;
    }

    private Map<String, Object> fetchEastMoneyFactor(
            FactorDef def,
            ExternalSourcesConfig.MacroSourceEntry source,
            Map<String, Object> m
    ) throws Exception {
        String secid = source.getFactorSymbolOverrides().getOrDefault(def.code(), EASTMONEY_FACTOR_MAP.get(def.code()));
        if (secid == null || secid.isBlank()) {
            m.put("ok", false);
            m.put("error", "东方财富未映射因子: " + def.code());
            return m;
        }
        m.put("yahooSymbol", secid);
        String base = source.getBaseUrl().isBlank() ? "https://push2his.eastmoney.com" : source.getBaseUrl();
        String url = base + "/api/qt/stock/kline/get?secid=" + secid
                + "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56&klt=15&fqt=0&end=20500101&lmt=12";
        String policy = (source.getProxyPolicy() == null || source.getProxyPolicy().isBlank())
                ? OutboundHttpClientFactory.POLICY_DIRECT : source.getProxyPolicy();
        HttpResponse<String> resp = httpFactory.sendGet(url, source.getTimeoutSec(), Map.of(
                "Referer", "https://quote.eastmoney.com/"
        ), policy);
        if (resp.statusCode() != 200) {
            m.put("ok", false);
            m.put("error", "EastMoney HTTP " + resp.statusCode());
            return m;
        }
        JsonNode root = MAPPER.readTree(resp.body());
        JsonNode data = root.path("data");
        JsonNode klines = data.path("klines");
        if (!klines.isArray() || klines.isEmpty()) {
            m.put("ok", false);
            m.put("error", "东方财富返回空数据 (" + secid + ")");
            return m;
        }
        List<Double> closes = new ArrayList<>(klines.size());
        for (JsonNode n : klines) {
            String[] parts = n.asText("").split(",");
            if (parts.length >= 3) {
                try {
                    double c = Double.parseDouble(parts[2].trim());
                    if (Double.isFinite(c) && c > 0.0) closes.add(c);
                } catch (NumberFormatException ignored) {}
            }
        }
        if (closes.isEmpty()) {
            m.put("ok", false);
            m.put("error", "东方财富无有效收盘价");
            return m;
        }
        double last = closes.get(closes.size() - 1);
        double prevClose = data.path("preKPrice").asDouble(closes.get(0));
        if (!Double.isFinite(prevClose) || prevClose <= 0.0) {
            prevClose = closes.get(0);
        }
        double ref1h = closes.get(Math.max(0, closes.size() - 5));
        double changeDayPct = ((last - prevClose) / prevClose) * 100.0;
        double change1hPct = ((last - ref1h) / ref1h) * 100.0;

        m.put("ok", true);
        m.put("price", round(last, def.decimals()));
        m.put("prevClose", round(prevClose, def.decimals()));
        m.put("changeAbs", round(last - prevClose, def.decimals()));
        m.put("changePct", round(changeDayPct, 2));
        m.put("change1hPct", round(change1hPct, 2));
        m.put("trend", change1hPct > 0.08 ? "UP" : change1hPct < -0.08 ? "DOWN" : "FLAT");
        return m;
    }

    static Map<String, Object> evaluateSafeHavenAlpharsix(Map<String, Map<String, Object>> byCode) {
        double dxyPct = pct(byCode.get("DXY"));
        double us10yPct = pct(byCode.get("US10Y"));
        double vixPct = pct(byCode.get("VIX"));
        double wtiPct = pct(byCode.get("WTI"));
        double goldPct = pct(byCode.get("GOLD_REF"));

        String code;
        String label;
        String goldBias;
        String summary;

        if (vixPct >= 2.5 && (us10yPct <= 0.1 || goldPct >= 0.25)) {
            code = "SAFE_HAVEN_BULL";
            label = "避险共振利多黄金";
            goldBias = "BULLISH";
            summary = String.format(java.util.Locale.ROOT, "VIX %+.2f%%; %s confirms safe-haven demand.", vixPct,
                    us10yPct <= 0.1 ? "US10Y" : "GOLD_REF");
        } else if (dxyPct >= 0.15 && us10yPct >= 0.4 && goldPct >= 0.15) {
            code = "GOLD_BULLISH_DIVERGENCE";
            label = "黄金抗跌强势背离";
            goldBias = "BULLISH";
            summary = String.format("美元(+%.2f%%)与美债收益率(+%.2f%%)同涨背景下黄金仍逆势走强(+%.2f%%)，提示独立强买盘介入，警惕逼空。", dxyPct, us10yPct, goldPct);
        } else if (dxyPct >= 0.20 && us10yPct >= 0.6) {
            code = "USD_YIELD_PRESSURE";
            label = "强美元+美债双杀压制";
            goldBias = "BEARISH";
            summary = String.format("美元指数(+%.2f%%)与10Y美债收益率(+%.2f%%)同步走高，压制无息黄金及欧系非美反弹空间。", dxyPct, us10yPct);
        } else if (dxyPct <= -0.20 && us10yPct <= -0.4) {
            code = "USD_WEAK_TAILWIND";
            label = "弱美元+低利率顺风";
            goldBias = "BULLISH";
            summary = String.format("美元指数(%.2f%%)与美债收益率(%.2f%%)同步回落，整体宏微观环境利多黄金与非美货币。", dxyPct, us10yPct);
        } else if (vixPct <= -2.8 && wtiPct >= 0.4) {
            code = "RISK_ON";
            label = "风险偏好回升 (Risk-On)";
            goldBias = "NEUTRAL";
            summary = String.format("恐慌指数 VIX 大幅回落(%.2f%%)且原油走强(+%.2f%%)，避险溢价消退，黄金易转入震荡消化。", vixPct, wtiPct);
        } else {
            code = "NEUTRAL";
            label = "跨资产联动平稳";
            goldBias = "NEUTRAL";
            summary = String.format("美元(%.2f%%)、美债10Y(%.2f%%)、VIX(%.2f%%)暂未形成极端共振，以品种自身多周期技术结构为主导。", dxyPct, us10yPct, vixPct);
        }

        List<String> missing = FACTORS.stream().map(FactorDef::code)
                .filter(key -> !usable(byCode.get(key))).toList();
        if (!missing.isEmpty()) {
            summary = (code.equals("NEUTRAL") ? "Insufficient macro coverage." : summary)
                    + " Missing factors: " + String.join(", ", missing);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("alpharsixCode", code);
        out.put("alpharsixLabel", label);
        out.put("goldBias", goldBias);
        out.put("summary", summary);
        out.put("missingFactors", missing);
        return out;
    }

    private static boolean usable(Map<String, Object> item) {
        return Double.isFinite(pct(item));
    }

    private static double pct(Map<String, Object> item) {
        if (item == null || !Boolean.TRUE.equals(item.get("ok"))) return Double.NaN;
        return item.get("changePct") instanceof Number n && Double.isFinite(n.doubleValue())
                ? n.doubleValue() : Double.NaN;
    }

    private Map<String, Object> markStale(Map<String, Object> src, String reason) {
        Map<String, Object> copy = new LinkedHashMap<>(src);
        copy.put("stale", true);
        copy.put("staleReason", reason);
        return appendBiases(copy);
    }

    private static Map<String, Object> emptyFallback(String reason) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("updatedAtUtcMs", System.currentTimeMillis());
        out.put("updatedAtIso", Instant.now().toString());
        out.put("stale", true);
        out.put("staleReason", reason);
        out.put("alpharsixCode", "NEUTRAL");
        out.put("alpharsixLabel", "等待宏观因子同步");
        out.put("goldBias", "NEUTRAL");
        out.put("summary", reason);
        out.put("factors", List.of());
        return out;
    }

    @SuppressWarnings("unchecked")
    private void loadDiskCacheQuietly() {
        try {
            if (Files.exists(cacheFilePath)) {
                Map<String, Object> map = MAPPER.readValue(cacheFilePath.toFile(), Map.class);
                this.cachedSnapshot = map;
                Object ts = map.get("updatedAtUtcMs");
                this.lastFetchedUtcMs = ts instanceof Number n ? n.longValue() : 0L;
            }
        } catch (Exception ex) {
            log.debug("Unable to read macro cache {}: {}", cacheFilePath, ex.getMessage());
        }
    }

    private void saveDiskCacheQuietly(Map<String, Object> data) {
        try {
            Files.createDirectories(cacheFilePath.getParent());
            Path tmp = cacheFilePath.getParent().resolve(".macro_context.tmp_" + System.nanoTime());
            MAPPER.writeValue(tmp.toFile(), data);
            try {
                Files.move(tmp, cacheFilePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, cacheFilePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ex) {
            log.debug("Failed to persist macro cache: {}", ex.getMessage());
        }
    }

    private static double round(double v, int decimals) {
        double p = Math.pow(10, decimals);
        return Math.round(v * p) / p;
    }
}
