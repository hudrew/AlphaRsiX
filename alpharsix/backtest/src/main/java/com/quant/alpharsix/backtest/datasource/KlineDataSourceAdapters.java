package com.quant.alpharsix.backtest.datasource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Built-in K-line data source adapters:
 * - MT5_LOCAL     (local MT5 terminal read-only push via AlpharsixBridgeEA, zero proxy/rate-limit)
 * - EASTMONEY     (mainland China direct-access FX & Metals Spot K-lines, zero proxy/API key)
 * - SINA_FX       (mainland China direct-access FX K-lines, zero proxy/API key)
 * - YAHOO_FINANCE (query1 / query2 / custom mirror, zero API key)
 * - TWELVE_DATA   (FX & Metals REST time_series)
 * - OANDA         (v20 REST candles)
 * - ALPHA_VANTAGE (FX_INTRADAY / FX_DAILY)
 * - BINANCE       (zero API key public klines, e.g. PAXGUSDT / EURUSDT)
 * - CUSTOM_HTTP   (generic JSON OHLC or Yahoo-compatible endpoint)
 * - LOCAL_CSV     (offline fallback reusing /data/ticks & /data/warmup)
 */
public final class KlineDataSourceAdapters {
    private static final ObjectMapper MAPPER = com.quant.alpharsix.ai.util.JsonYamlMappers.json();
    private static final DateTimeFormatter SPACE_DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter SPACE_HM_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final ZoneId BJT_ZONE = ZoneId.of("Asia/Shanghai");

    private static final Map<String, String> EASTMONEY_DEFAULT_MAP = Map.ofEntries(
            Map.entry("XAUUSD", "122.XAU"),
            Map.entry("XAGUSD", "122.XAG"),
            Map.entry("EURUSD", "119.EURUSD"),
            Map.entry("GBPUSD", "119.GBPUSD"),
            Map.entry("USDJPY", "119.USDJPY"),
            Map.entry("AUDUSD", "119.AUDUSD"),
            Map.entry("USDCAD", "119.USDCAD"),
            Map.entry("USDCHF", "119.USDCHF"),
            Map.entry("NZDUSD", "119.NZDUSD"),
            Map.entry("EURJPY", "119.EURJPY"),
            Map.entry("GBPJPY", "119.GBPJPY"),
            Map.entry("EURGBP", "119.EURGBP")
    );

    private static final Map<String, String> SINA_FX_DEFAULT_MAP = Map.ofEntries(
            Map.entry("EURUSD", "fx_seurusd"),
            Map.entry("GBPUSD", "fx_sgbpusd"),
            Map.entry("USDJPY", "fx_susdjpy"),
            Map.entry("AUDUSD", "fx_saudusd"),
            Map.entry("USDCAD", "fx_susdcad"),
            Map.entry("USDCHF", "fx_susdchf"),
            Map.entry("NZDUSD", "fx_snzdusd"),
            Map.entry("EURJPY", "fx_seurjpy"),
            Map.entry("GBPJPY", "fx_sgbpjpy"),
            Map.entry("EURGBP", "fx_seurgbp")
    );

    private static final Map<String, String> YAHOO_DEFAULT_MAP = Map.ofEntries(
            Map.entry("XAUUSD", "GC=F"),
            Map.entry("XAGUSD", "SI=F"),
            Map.entry("EURUSD", "EURUSD=X"),
            Map.entry("GBPUSD", "GBPUSD=X"),
            Map.entry("USDJPY", "JPY=X"),
            Map.entry("AUDUSD", "AUDUSD=X"),
            Map.entry("USDCAD", "CAD=X"),
            Map.entry("USDCHF", "CHF=X"),
            Map.entry("NZDUSD", "NZDUSD=X"),
            Map.entry("EURJPY", "EURJPY=X"),
            Map.entry("GBPJPY", "GBPJPY=X"),
            Map.entry("EURGBP", "EURGBP=X")
    );

    private static final Map<String, String> BINANCE_DEFAULT_MAP = Map.of(
            "XAUUSD", "PAXGUSDT",
            "EURUSD", "EURUSDT",
            "AUDUSD", "AUDUSDT"
    );

    private final OutboundHttpClientFactory httpFactory;
    private final Mt5LocalQuoteStore mt5LocalQuoteStore;
    private final Map<String, KlineDataSourceAdapter> registry;

    public KlineDataSourceAdapters() {
        this(new OutboundHttpClientFactory(), null);
    }

    public KlineDataSourceAdapters(OutboundHttpClientFactory httpFactory) {
        this(httpFactory, null);
    }

    public KlineDataSourceAdapters(OutboundHttpClientFactory httpFactory, Mt5LocalQuoteStore mt5LocalQuoteStore) {
        this.httpFactory = httpFactory != null ? httpFactory : new OutboundHttpClientFactory();
        this.mt5LocalQuoteStore = mt5LocalQuoteStore;

        Map<String, KlineDataSourceAdapter> map = new LinkedHashMap<>();
        register(map, new Mt5LocalAdapter());
        register(map, new EastMoneyAdapter());
        register(map, new SinaFxAdapter());
        register(map, new YahooFinanceAdapter());
        register(map, new TwelveDataAdapter());
        register(map, new OandaAdapter());
        register(map, new AlphaVantageAdapter());
        register(map, new BinanceAdapter());
        register(map, new CustomHttpAdapter());
        register(map, new LocalCsvAdapter());
        this.registry = Map.copyOf(map);
    }

    public Mt5LocalQuoteStore mt5LocalQuoteStore() {
        return mt5LocalQuoteStore;
    }

    private static void register(Map<String, KlineDataSourceAdapter> map, KlineDataSourceAdapter adapter) {
        map.put(adapter.type(), adapter);
    }

    public KlineDataSourceAdapter require(String type) {
        String key = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        KlineDataSourceAdapter adapter = registry.get(key);
        if (adapter == null) {
            throw new IllegalArgumentException("未注册的数据源适配器类型: " + type);
        }
        return adapter;
    }

    public List<Map<String, Object>> supportedTypeMetadata() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(typeMeta("MT5_LOCAL", "本机 MT5 终端直连源 (免代理)", false, "",
                "由本机 AlpharsixBridgeEA.mq5 只读推送的经纪商原生 1m/1h/1d K线与真实点差，零代理零限流、与实盘100%对齐"));
        list.add(typeMeta("EASTMONEY", "东方财富国内直连 (免代理)", false, "https://push2his.eastmoney.com",
                "国内免代理直连、零 Key，全覆盖 12 个外汇与现货黄金/白银品种 1m/1h/1d K 线"));
        list.add(typeMeta("SINA_FX", "新浪财经国内外汇 (免代理)", false, "https://vip.stock.finance.sina.com.cn",
                "国内免代理直连、零 Key，覆盖 10 大主流直盘/交叉盘 1m/1h/1d 外汇 K 线（适合单品种兜底）"));
        list.add(typeMeta("YAHOO_FINANCE", "Yahoo Finance Chart API", false, "https://query1.finance.yahoo.com",
                "免 API Key，支持全 12 品种 1m/1h/1d 及期货真实成交量（海外节点，建议走代理池）"));
        list.add(typeMeta("TWELVE_DATA", "Twelve Data REST", true, "https://api.twelvedata.com",
                "专业外汇/贵金属现货 K 线接口（需 API Key）"));
        list.add(typeMeta("OANDA", "OANDA v20 REST", true, "https://api-fxpractice.oanda.com",
                "经纪商级外汇/XAU_USD 蜡烛图接口（需 Bearer Token）"));
        list.add(typeMeta("ALPHA_VANTAGE", "Alpha Vantage FX", true, "https://www.alphavantage.co",
                "Alpha Vantage 外汇 REST K 线（需 API Key）"));
        list.add(typeMeta("BINANCE", "Binance Public Klines", false, "https://api.binance.com",
                "免 API Key 币安公共接口（支持 PAXGUSDT/EURUSDT 等映射）"));
        list.add(typeMeta("CUSTOM_HTTP", "自定义 HTTP JSON 源", false, "http://127.0.0.1:9000/klines?symbol={symbol}&interval={interval}&limit={limit}",
                "支持任意兼容 JSON 数组 / {bars:[...]} / Yahoo 格式的自定义行情网关（亦可接本地 Python MT5 网关）"));
        list.add(typeMeta("LOCAL_CSV", "本地 MT5 CSV 兜底源", false, "",
                "离线只读降级源：复用 /data/ticks 与 /data/warmup 本地 CSV 文件"));
        return list;
    }

    private static Map<String, Object> typeMeta(String type, String label, boolean requiresApiKey, String defaultUrl, String hint) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("label", label);
        m.put("requiresApiKey", requiresApiKey);
        m.put("defaultBaseUrl", defaultUrl);
        m.put("hint", hint);
        return m;
    }

    private HttpResponse<String> sendGet(String url, int timeoutSec, Map<String, String> headers, String proxyPolicy)
            throws IOException, InterruptedException {
        return httpFactory.sendGet(url, timeoutSec, headers, proxyPolicy);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static List<KlineBar> normalizeBars(List<KlineBar> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        TreeMap<Long, KlineBar> dedup = new TreeMap<>();
        for (KlineBar b : raw) {
            if (b == null || b.openSec() <= 0) continue;
            if (!Double.isFinite(b.open()) || !Double.isFinite(b.high())
                    || !Double.isFinite(b.low()) || !Double.isFinite(b.close())) {
                continue;
            }
            if (b.open() <= 0 || b.high() <= 0 || b.low() <= 0 || b.close() <= 0) continue;
            double hi = Math.max(Math.max(b.open(), b.close()), Math.max(b.high(), b.low()));
            double lo = Math.min(Math.min(b.open(), b.close()), Math.min(b.high(), b.low()));
            dedup.put(b.openSec(), new KlineBar(b.openSec(), b.open(), hi, lo, b.close(), Math.max(0L, b.volume())));
        }
        return new ArrayList<>(dedup.values());
    }

    private static long parseFlexibleTimestampSec(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return -1L;
        if (node.isNumber()) {
            long val = node.asLong();
            return val > 10_000_000_000L ? val / 1000L : val;
        }
        String text = node.asText("").trim();
        if (text.isEmpty()) return -1L;
        try {
            long num = Long.parseLong(text);
            return num > 10_000_000_000L ? num / 1000L : num;
        } catch (NumberFormatException ignored) {
        }
        try {
            return Instant.parse(text).getEpochSecond();
        } catch (Exception ignored) {
        }
        try {
            if (text.length() == 10 && text.charAt(4) == '-' && text.charAt(7) == '-') {
                return LocalDate.parse(text).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
            }
            return LocalDateTime.parse(text.replace('T', ' '), SPACE_DT_FMT).toEpochSecond(ZoneOffset.UTC);
        } catch (Exception ignored) {
        }
        return -1L;
    }

    private static List<KlineBar> parseYahooChartJson(JsonNode root) {
        JsonNode errorNode = root.path("chart").path("error");
        if (!errorNode.isMissingNode() && !errorNode.isNull()) {
            String desc = errorNode.path("description").asText(errorNode.toString());
            throw new IllegalStateException("Yahoo Chart API 错误: " + desc);
        }
        JsonNode resultArr = root.path("chart").path("result");
        if (!resultArr.isArray() || resultArr.isEmpty()) {
            return List.of();
        }
        JsonNode res = resultArr.get(0);
        JsonNode tsArr = res.path("timestamp");
        JsonNode quoteArr = res.path("indicators").path("quote");
        if (!tsArr.isArray() || !quoteArr.isArray() || quoteArr.isEmpty()) {
            return List.of();
        }
        JsonNode quote = quoteArr.get(0);
        JsonNode opens = quote.path("open");
        JsonNode highs = quote.path("high");
        JsonNode lows = quote.path("low");
        JsonNode closes = quote.path("close");
        JsonNode volumes = quote.path("volume");

        List<KlineBar> bars = new ArrayList<>(tsArr.size());
        for (int i = 0; i < tsArr.size(); i++) {
            if (tsArr.get(i) == null || tsArr.get(i).isNull()
                    || opens.get(i) == null || opens.get(i).isNull()
                    || highs.get(i) == null || highs.get(i).isNull()
                    || lows.get(i) == null || lows.get(i).isNull()
                    || closes.get(i) == null || closes.get(i).isNull()) {
                continue;
            }
            long vol = (volumes != null && volumes.isArray() && i < volumes.size()
                    && volumes.get(i) != null && !volumes.get(i).isNull())
                    ? Math.max(0L, volumes.get(i).asLong())
                    : 0L;
            bars.add(new KlineBar(
                    tsArr.get(i).asLong(),
                    opens.get(i).asDouble(),
                    highs.get(i).asDouble(),
                    lows.get(i).asDouble(),
                    closes.get(i).asDouble(),
                    vol
            ));
        }
        return normalizeBars(bars);
    }

    // =========================================================================
    // 0A. Local MT5 Read-Only Quote Store Adapter (zero proxy, broker-aligned)
    // =========================================================================
    static String mt5Symbol(KlineDataSourceConfig.SourceEntry source, String symbol) {
        String sym = symbol.trim().toUpperCase(Locale.ROOT);
        return source.getSymbolOverrides().getOrDefault(sym, sym);
    }

    private final class Mt5LocalAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "MT5_LOCAL"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit) {
            if (mt5LocalQuoteStore == null) {
                throw new IllegalStateException("MT5 本地行情缓存未初始化");
            }
            String mapped = mt5Symbol(source, symbol);
            List<KlineBar> bars = mt5LocalQuoteStore.getBars(mapped, interval, limit);
            if (bars.isEmpty()) {
                throw new IllegalStateException("本机 MT5 尚未推送 " + mapped + " (" + interval + ") 行情（请在 MT5 挂载 AlpharsixBridgeEA 并开启 InpPushMarketBars）");
            }
            return bars;
        }
    }

    // =========================================================================
    // 0B. EastMoney Domestic Direct-Access Adapter (mainland China, zero proxy)
    // =========================================================================
    private final class EastMoneyAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "EASTMONEY"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String secid = source.getSymbolOverrides().getOrDefault(sym, EASTMONEY_DEFAULT_MAP.get(sym));
            if (secid == null || secid.isBlank()) {
                throw new IllegalArgumentException("东方财富源未配置品种 secid 映射: " + sym + "（可在 symbolOverrides 中添加，如 XAUUSD=122.XAU）");
            }
            String klt = switch (interval) {
                case "1h" -> "60";
                case "1d" -> "101";
                default -> "1";
            };
            int lmt = Math.max(10, Math.min(2000, limit <= 0 ? 720 : limit));
            String base = source.getBaseUrl().isBlank() ? "https://push2his.eastmoney.com" : source.getBaseUrl();
            String url = base + "/api/qt/stock/kline/get?secid=" + enc(secid)
                    + "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56&klt=" + klt
                    + "&fqt=0&end=20500101&lmt=" + lmt;
            String policy = (source.getProxyPolicy() == null || source.getProxyPolicy().isBlank())
                    ? OutboundHttpClientFactory.POLICY_DIRECT : source.getProxyPolicy();
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), Map.of(
                    "Referer", "https://quote.eastmoney.com/"
            ), policy);
            if (resp.statusCode() != 200) {
                throw new IOException("EastMoney HTTP " + resp.statusCode() + " (" + secid + ")");
            }
            JsonNode root = MAPPER.readTree(resp.body());
            JsonNode klines = root.path("data").path("klines");
            if (!klines.isArray() || klines.isEmpty()) {
                return List.of();
            }
            long barDurationSec = switch (interval) {
                case "1h" -> 3600L;
                case "1d" -> 0L;
                default -> 60L;
            };
            List<KlineBar> bars = new ArrayList<>(klines.size());
            for (JsonNode item : klines) {
                String line = item.asText("");
                String[] parts = line.split(",");
                if (parts.length < 5) continue;
                long openSec = parseEastMoneyTimestampSec(parts[0].trim(), barDurationSec);
                if (openSec <= 0) continue;
                // EastMoney fields2=f51(time), f52(open), f53(close), f54(high), f55(low), f56(volume)
                double o = Double.parseDouble(parts[1].trim());
                double c = Double.parseDouble(parts[2].trim());
                double h = Double.parseDouble(parts[3].trim());
                double l = Double.parseDouble(parts[4].trim());
                long v = parts.length >= 6 ? Math.max(0L, Math.round(Double.parseDouble(parts[5].trim()))) : 0L;
                bars.add(new KlineBar(openSec, o, h, l, c, v));
            }
            List<KlineBar> norm = normalizeBars(bars);
            if (limit > 0 && norm.size() > limit) {
                return norm.subList(norm.size() - limit, norm.size());
            }
            return norm;
        }
    }

    private static long parseEastMoneyTimestampSec(String ts, long barDurationSec) {
        try {
            if (ts.length() == 10 && ts.charAt(4) == '-' && ts.charAt(7) == '-') {
                return LocalDate.parse(ts).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
            }
            LocalDateTime bjtDt = (ts.length() == 16)
                    ? LocalDateTime.parse(ts, SPACE_HM_FMT)
                    : LocalDateTime.parse(ts, SPACE_DT_FMT);
            // EastMoney stamps intraday bars with their close time in Asia/Shanghai (UTC+8)
            long closeSec = bjtDt.atZone(BJT_ZONE).toEpochSecond();
            return closeSec - barDurationSec;
        } catch (Exception ignored) {
            return -1L;
        }
    }

    // =========================================================================
    // 0C. Sina Finance Domestic FX Direct-Access Adapter (mainland China)
    // =========================================================================
    private final class SinaFxAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "SINA_FX"; }

        @Override
        public boolean supportsSymbol(KlineDataSourceConfig.SourceEntry source, String symbol) {
            String canonical = symbol.trim().toUpperCase(Locale.ROOT);
            String mapped = source.getSymbolOverrides().getOrDefault(canonical, SINA_FX_DEFAULT_MAP.get(canonical));
            return mapped != null && !mapped.isBlank();
        }

        @Override
        public String healthProbeSymbol(KlineDataSourceConfig.SourceEntry source, String preferredSymbol) {
            if (supportsSymbol(source, preferredSymbol)) return preferredSymbol;
            if (supportsSymbol(source, "EURUSD")) return "EURUSD";
            return SINA_FX_DEFAULT_MAP.keySet().stream().sorted()
                    .filter(symbol -> supportsSymbol(source, symbol)).findFirst().orElse(preferredSymbol);
        }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String mapped = source.getSymbolOverrides().getOrDefault(sym, SINA_FX_DEFAULT_MAP.get(sym));
            if (mapped == null || mapped.isBlank()) {
                throw new IllegalArgumentException("新浪外汇源未配置品种映射: " + sym + "（原生支持 10 大外汇对，贵金属建议使用东财或 MT5 本地源）");
            }
            String base = source.getBaseUrl().isBlank() ? "https://vip.stock.finance.sina.com.cn" : source.getBaseUrl();
            String policy = (source.getProxyPolicy() == null || source.getProxyPolicy().isBlank())
                    ? OutboundHttpClientFactory.POLICY_DIRECT : source.getProxyPolicy();
            Map<String, String> headers = Map.of("Referer", "https://finance.sina.com.cn");

            if ("1d".equals(interval)) {
                String url = base + "/forex/api/jsonp.php/var/NewForexService.getDayKline?symbol=" + enc(mapped);
                HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), headers, policy);
                if (resp.statusCode() != 200) {
                    throw new IOException("Sina FX Daily HTTP " + resp.statusCode() + " (" + mapped + ")");
                }
                String inner = extractJsonpPayload(resp.body());
                if (inner.startsWith("\"") && inner.endsWith("\"") && inner.length() >= 2) {
                    inner = inner.substring(1, inner.length() - 1);
                }
                List<KlineBar> bars = new ArrayList<>();
                for (String rec : inner.split("\\|")) {
                    String trimmed = rec.trim();
                    if (trimmed.isEmpty()) continue;
                    String[] f = trimmed.split(",");
                    if (f.length < 5) continue;
                    try {
                        // Sina getDayKline: date, open, low, high, close
                        long sec = LocalDate.parse(f[0].trim()).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
                        double o = Double.parseDouble(f[1].trim());
                        double l = Double.parseDouble(f[2].trim());
                        double h = Double.parseDouble(f[3].trim());
                        double c = Double.parseDouble(f[4].trim());
                        bars.add(new KlineBar(sec, o, h, l, c, 0L));
                    } catch (Exception ignored) {
                    }
                }
                List<KlineBar> norm = normalizeBars(bars);
                return (limit > 0 && norm.size() > limit) ? norm.subList(norm.size() - limit, norm.size()) : norm;
            }

            int scale = "1h".equals(interval) ? 60 : 1;
            int datalen = Math.max(10, Math.min(1023, limit <= 0 ? 720 : limit));
            String url = base + "/forex/api/jsonp.php/var/NewForexService.getMinKline?symbol="
                    + enc(mapped) + "&scale=" + scale + "&datalen=" + datalen;
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), headers, policy);
            if (resp.statusCode() != 200) {
                throw new IOException("Sina FX HTTP " + resp.statusCode() + " (" + mapped + ")");
            }
            String json = extractJsonpPayload(resp.body());
            JsonNode arr = MAPPER.readTree(json);
            if (!arr.isArray()) {
                return List.of();
            }
            List<KlineBar> bars = new ArrayList<>(arr.size());
            for (JsonNode n : arr) {
                String d = n.path("d").asText("").trim();
                if (d.isEmpty()) continue;
                try {
                    LocalDateTime bjtDt = LocalDateTime.parse(d, SPACE_DT_FMT);
                    long openSec = bjtDt.atZone(BJT_ZONE).toEpochSecond();
                    double o = Double.parseDouble(n.path("o").asText());
                    double h = Double.parseDouble(n.path("h").asText());
                    double l = Double.parseDouble(n.path("l").asText());
                    double c = Double.parseDouble(n.path("c").asText());
                    bars.add(new KlineBar(openSec, o, h, l, c, 0L));
                } catch (Exception ignored) {
                }
            }
            List<KlineBar> norm = normalizeBars(bars);
            return (limit > 0 && norm.size() > limit) ? norm.subList(norm.size() - limit, norm.size()) : norm;
        }
    }

    private static String extractJsonpPayload(String body) {
        if (body == null) return "[]";
        String s = body.trim();
        int open = s.indexOf('(');
        int close = s.lastIndexOf(')');
        if (open >= 0 && close > open) {
            return s.substring(open + 1, close).trim();
        }
        return s;
    }

    // =========================================================================
    // 1. Yahoo Finance Adapter (query1 / query2 / custom mirror)
    // =========================================================================
    private final class YahooFinanceAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "YAHOO_FINANCE"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String mapped = source.getSymbolOverrides().getOrDefault(sym,
                    YAHOO_DEFAULT_MAP.getOrDefault(sym, sym + "=X"));
            String range;
            String yInterval;
            switch (interval) {
                case "1h" -> { range = "1mo"; yInterval = "1h"; }
                case "1d" -> { range = "3mo"; yInterval = "1d"; }
                default -> { range = limit <= 10 ? "1d" : "1d"; yInterval = "1m"; }
            }
            String base = source.getBaseUrl().isBlank() ? "https://query1.finance.yahoo.com" : source.getBaseUrl();
            String url = base + "/v8/finance/chart/" + enc(mapped) + "?range=" + range + "&interval=" + yInterval;
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), Map.of(), source.getProxyPolicy());
            if (resp.statusCode() != 200) {
                throw new IOException("Yahoo API HTTP " + resp.statusCode() + " (" + mapped + ")");
            }
            JsonNode root = MAPPER.readTree(resp.body());
            List<KlineBar> bars = parseYahooChartJson(root);
            if (limit > 0 && bars.size() > limit) {
                return bars.subList(bars.size() - limit, bars.size());
            }
            return bars;
        }
    }

    // =========================================================================
    // 2. Twelve Data Adapter
    // =========================================================================
    private final class TwelveDataAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "TWELVE_DATA"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String apiKey = source.resolveApiKey();
            if (apiKey.isBlank()) {
                throw new IllegalStateException("Twelve Data 未配置 API Key（请填写 apiKey 或设置环境变量 " + source.getApiKeyEnv() + "）");
            }
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String defaultMapped = sym.length() == 6 ? sym.substring(0, 3) + "/" + sym.substring(3) : sym;
            String mapped = source.getSymbolOverrides().getOrDefault(sym, defaultMapped);
            String tdInterval = switch (interval) {
                case "1h" -> "1h";
                case "1d" -> "1day";
                default -> "1min";
            };
            int outputsize = Math.max(5, Math.min(5000, limit <= 0 ? 720 : limit));
            String base = source.getBaseUrl().isBlank() ? "https://api.twelvedata.com" : source.getBaseUrl();
            String url = base + "/time_series?symbol=" + enc(mapped)
                    + "&interval=" + tdInterval
                    + "&outputsize=" + outputsize
                    + "&timezone=UTC&apikey=" + enc(apiKey);
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), Map.of(), source.getProxyPolicy());
            if (resp.statusCode() != 200) {
                throw new IOException("Twelve Data HTTP " + resp.statusCode());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            if ("error".equalsIgnoreCase(root.path("status").asText())) {
                throw new IOException("Twelve Data 错误: " + root.path("message").asText("unknown error"));
            }
            JsonNode values = root.path("values");
            if (!values.isArray()) {
                return List.of();
            }
            List<KlineBar> bars = new ArrayList<>(values.size());
            for (JsonNode n : values) {
                long sec = parseFlexibleTimestampSec(n.path("datetime"));
                bars.add(new KlineBar(
                        sec,
                        n.path("open").asDouble(),
                        n.path("high").asDouble(),
                        n.path("low").asDouble(),
                        n.path("close").asDouble(),
                        n.path("volume").asLong(0L)
                ));
            }
            return normalizeBars(bars);
        }
    }

    // =========================================================================
    // 3. OANDA v20 REST Adapter
    // =========================================================================
    private final class OandaAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "OANDA"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String apiKey = source.resolveApiKey();
            if (apiKey.isBlank()) {
                throw new IllegalStateException("OANDA 未配置 Bearer Token（请填写 apiKey 或设置环境变量 " + source.getApiKeyEnv() + "）");
            }
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String defaultMapped = sym.length() == 6 ? sym.substring(0, 3) + "_" + sym.substring(3) : sym;
            String mapped = source.getSymbolOverrides().getOrDefault(sym, defaultMapped);
            String gran = switch (interval) {
                case "1h" -> "H1";
                case "1d" -> "D";
                default -> "M1";
            };
            int count = Math.max(5, Math.min(5000, limit <= 0 ? 720 : limit));
            String base = source.getBaseUrl().isBlank() ? "https://api-fxpractice.oanda.com" : source.getBaseUrl();
            String url = base + "/v3/instruments/" + enc(mapped) + "/candles?granularity=" + gran + "&count=" + count + "&price=M";
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), Map.of(
                    "Authorization", "Bearer " + apiKey,
                    "Accept-Datetime-Format", "UNIX"
            ), source.getProxyPolicy());
            if (resp.statusCode() != 200) {
                throw new IOException("OANDA HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 140));
            }
            JsonNode root = MAPPER.readTree(resp.body());
            JsonNode candles = root.path("candles");
            if (!candles.isArray()) {
                return List.of();
            }
            List<KlineBar> bars = new ArrayList<>(candles.size());
            for (JsonNode c : candles) {
                JsonNode mid = c.path("mid");
                if (mid.isMissingNode()) continue;
                String timeRaw = c.path("time").asText("");
                long sec;
                try {
                    sec = (long) Double.parseDouble(timeRaw);
                } catch (NumberFormatException e) {
                    sec = parseFlexibleTimestampSec(c.path("time"));
                }
                bars.add(new KlineBar(
                        sec,
                        mid.path("o").asDouble(),
                        mid.path("h").asDouble(),
                        mid.path("l").asDouble(),
                        mid.path("c").asDouble(),
                        c.path("volume").asLong(0L)
                ));
            }
            return normalizeBars(bars);
        }
    }

    // =========================================================================
    // 4. Alpha Vantage FX Adapter
    // =========================================================================
    private final class AlphaVantageAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "ALPHA_VANTAGE"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String apiKey = source.resolveApiKey();
            if (apiKey.isBlank()) {
                throw new IllegalStateException("Alpha Vantage 未配置 API Key（请填写 apiKey 或设置环境变量 " + source.getApiKeyEnv() + "）");
            }
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String mapped = source.getSymbolOverrides().getOrDefault(sym, sym);
            if (mapped.length() < 6) {
                throw new IllegalArgumentException("Alpha Vantage 需要 6 位货币对编码: " + mapped);
            }
            String from = mapped.substring(0, 3);
            String to = mapped.substring(mapped.length() - 3);
            String base = source.getBaseUrl().isBlank() ? "https://www.alphavantage.co" : source.getBaseUrl();
            String url = "1d".equals(interval)
                    ? base + "/query?function=FX_DAILY&from_symbol=" + enc(from) + "&to_symbol=" + enc(to) + "&outputsize=compact&apikey=" + enc(apiKey)
                    : base + "/query?function=FX_INTRADAY&from_symbol=" + enc(from) + "&to_symbol=" + enc(to)
                    + "&interval=" + ("1h".equals(interval) ? "60min" : "1min") + "&outputsize=compact&apikey=" + enc(apiKey);
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), Map.of(), source.getProxyPolicy());
            if (resp.statusCode() != 200) {
                throw new IOException("Alpha Vantage HTTP " + resp.statusCode());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            if (root.has("Error Message")) {
                throw new IOException("Alpha Vantage 错误: " + root.path("Error Message").asText());
            }
            if (root.has("Note")) {
                throw new IOException("Alpha Vantage 限流: " + root.path("Note").asText());
            }
            if (root.has("Information")) {
                throw new IOException("Alpha Vantage 提示: " + root.path("Information").asText());
            }
            JsonNode seriesNode = null;
            var fields = root.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (e.getKey().startsWith("Time Series")) {
                    seriesNode = e.getValue();
                    break;
                }
            }
            if (seriesNode == null || !seriesNode.isObject()) {
                return List.of();
            }
            List<KlineBar> bars = new ArrayList<>();
            var it = seriesNode.fields();
            while (it.hasNext()) {
                var e = it.next();
                long sec = parseFlexibleTimestampSec(MAPPER.getNodeFactory().textNode(e.getKey()));
                JsonNode v = e.getValue();
                bars.add(new KlineBar(
                        sec,
                        v.path("1. open").asDouble(),
                        v.path("2. high").asDouble(),
                        v.path("3. low").asDouble(),
                        v.path("4. close").asDouble(),
                        0L
                ));
            }
            List<KlineBar> norm = normalizeBars(bars);
            if (limit > 0 && norm.size() > limit) {
                return norm.subList(norm.size() - limit, norm.size());
            }
            return norm;
        }
    }

    // =========================================================================
    // 5. Binance Public Klines Adapter (zero key, PAXGUSDT / EURUSDT etc.)
    // =========================================================================
    private final class BinanceAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "BINANCE"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String mapped = source.getSymbolOverrides().getOrDefault(sym, BINANCE_DEFAULT_MAP.get(sym));
            if (mapped == null || mapped.isBlank()) {
                throw new IllegalArgumentException("Binance 源未配置品种映射: " + sym + "（可在 symbolOverrides 中添加映射）");
            }
            String bInterval = switch (interval) {
                case "1h" -> "1h";
                case "1d" -> "1d";
                default -> "1m";
            };
            int lim = Math.max(5, Math.min(1000, limit <= 0 ? 720 : limit));
            String base = source.getBaseUrl().isBlank() ? "https://api.binance.com" : source.getBaseUrl();
            String url = base + "/api/v3/klines?symbol=" + enc(mapped) + "&interval=" + bInterval + "&limit=" + lim;
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), Map.of(), source.getProxyPolicy());
            if (resp.statusCode() != 200) {
                throw new IOException("Binance HTTP " + resp.statusCode() + " (" + mapped + ")");
            }
            JsonNode arr = MAPPER.readTree(resp.body());
            if (!arr.isArray()) {
                return List.of();
            }
            List<KlineBar> bars = new ArrayList<>(arr.size());
            for (JsonNode row : arr) {
                if (!row.isArray() || row.size() < 6) continue;
                long openSec = row.get(0).asLong() / 1000L;
                bars.add(new KlineBar(
                        openSec,
                        row.get(1).asDouble(),
                        row.get(2).asDouble(),
                        row.get(3).asDouble(),
                        row.get(4).asDouble(),
                        Math.round(row.get(5).asDouble())
                ));
            }
            return normalizeBars(bars);
        }
    }

    // =========================================================================
    // 6. Custom Generic HTTP JSON Adapter
    // =========================================================================
    private final class CustomHttpAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "CUSTOM_HTTP"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit)
                throws Exception {
            String sym = symbol.trim().toUpperCase(Locale.ROOT);
            String mapped = source.getSymbolOverrides().getOrDefault(sym, sym);
            String apiKey = source.resolveApiKey();
            int lim = limit <= 0 ? 720 : limit;

            String url = source.getBaseUrl();
            boolean hasTemplate = url.contains("{symbol}") || url.contains("{interval}") || url.contains("{limit}");
            if (hasTemplate) {
                url = url.replace("{symbol}", enc(mapped))
                        .replace("{interval}", enc(interval))
                        .replace("{limit}", String.valueOf(lim))
                        .replace("{apiKey}", enc(apiKey));
            } else {
                String sep = url.contains("?") ? "&" : "?";
                url = url + sep + "symbol=" + enc(mapped) + "&interval=" + enc(interval) + "&limit=" + lim;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            if (!apiKey.isBlank() && !source.getBaseUrl().contains("{apiKey}")) {
                headers.put("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = sendGet(url, source.getTimeoutSec(), headers, source.getProxyPolicy());
            if (resp.statusCode() != 200) {
                throw new IOException("Custom HTTP " + resp.statusCode() + " (" + mapped + ")");
            }
            JsonNode root = MAPPER.readTree(resp.body());
            if (root.has("chart") && root.path("chart").has("result")) {
                List<KlineBar> yBars = parseYahooChartJson(root);
                return (limit > 0 && yBars.size() > limit) ? yBars.subList(yBars.size() - limit, yBars.size()) : yBars;
            }
            JsonNode arr = root.isArray() ? root
                    : (root.has("bars") && root.path("bars").isArray() ? root.path("bars")
                    : (root.has("data") && root.path("data").isArray() ? root.path("data") : null));
            if (arr == null || !arr.isArray()) {
                return List.of();
            }
            List<KlineBar> bars = new ArrayList<>(arr.size());
            for (JsonNode n : arr) {
                if (n.isArray() && n.size() >= 5) {
                    long sec = parseFlexibleTimestampSec(n.get(0));
                    long vol = n.size() >= 6 ? Math.round(n.get(5).asDouble(0)) : 0L;
                    bars.add(new KlineBar(sec, n.get(1).asDouble(), n.get(2).asDouble(), n.get(3).asDouble(), n.get(4).asDouble(), vol));
                } else if (n.isObject()) {
                    long sec = parseFlexibleTimestampSec(firstPresent(n, "openSec", "time", "timestamp", "t", "datetime"));
                    double o = firstDouble(n, "open", "o");
                    double h = firstDouble(n, "high", "h");
                    double l = firstDouble(n, "low", "l");
                    double c = firstDouble(n, "close", "c");
                    long v = firstLong(n, "volume", "vol", "v");
                    bars.add(new KlineBar(sec, o, h, l, c, v));
                }
            }
            List<KlineBar> norm = normalizeBars(bars);
            if (limit > 0 && norm.size() > limit) {
                return norm.subList(norm.size() - limit, norm.size());
            }
            return norm;
        }
    }

    // =========================================================================
    // 7. Local MT5 CSV Fallback Adapter
    // =========================================================================
    private static final class LocalCsvAdapter implements KlineDataSourceAdapter {
        @Override
        public String type() { return "LOCAL_CSV"; }

        @Override
        public List<KlineBar> fetchOhlc(KlineDataSourceConfig.SourceEntry source, String symbol, String interval, int limit) {
            return List.of();
        }

        @Override
        public HealthProbeResult probe(KlineDataSourceConfig.SourceEntry source, String symbol, Path tickDir) {
            long t0 = System.currentTimeMillis();
            if (tickDir == null || !Files.isDirectory(tickDir)) {
                return new HealthProbeResult(false, System.currentTimeMillis() - t0, 0, null, Double.NaN,
                        "本地 Tick 目录不存在: " + tickDir);
            }
            try (Stream<Path> s = Files.list(tickDir)) {
                List<Path> csvs = s.filter(Files::isRegularFile)
                        .filter(p -> {
                            String fn = p.getFileName().toString().toLowerCase(Locale.ROOT);
                            return fn.endsWith(".csv") && !fn.contains("news_calendar");
                        })
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
                long latency = System.currentTimeMillis() - t0;
                if (csvs.isEmpty()) {
                    return new HealthProbeResult(false, latency, 0, null, Double.NaN,
                            "本地目录暂无可用 Tick CSV 文件");
                }
                String upperSym = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
                Path preferred = csvs.stream()
                        .filter(p -> p.getFileName().toString().toUpperCase(Locale.ROOT).startsWith(upperSym))
                        .findFirst()
                        .orElse(csvs.get(0));
                String modifiedIso = Files.getLastModifiedTime(preferred).toInstant().toString();
                return new HealthProbeResult(true, latency, csvs.size(), modifiedIso, Double.NaN,
                        "本地 CSV 就绪 (" + csvs.size() + " 个文件, 最新: " + preferred.getFileName() + ")");
            } catch (IOException ex) {
                return new HealthProbeResult(false, System.currentTimeMillis() - t0, 0, null, Double.NaN,
                        "扫描本地 CSV 失败: " + ex.getMessage());
            }
        }
    }

    private static JsonNode firstPresent(JsonNode obj, String... keys) {
        for (String k : keys) {
            if (obj.has(k) && !obj.get(k).isNull()) return obj.get(k);
        }
        return null;
    }

    private static double firstDouble(JsonNode obj, String... keys) {
        JsonNode n = firstPresent(obj, keys);
        return n == null ? Double.NaN : n.asDouble(Double.NaN);
    }

    private static long firstLong(JsonNode obj, String... keys) {
        JsonNode n = firstPresent(obj, keys);
        return n == null ? 0L : Math.max(0L, Math.round(n.asDouble(0.0)));
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
