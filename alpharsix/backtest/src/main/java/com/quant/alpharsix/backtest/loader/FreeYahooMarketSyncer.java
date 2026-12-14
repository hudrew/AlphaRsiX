package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Built-in free public market data syncer (Yahoo Finance public chart API, zero API key required).
 * Fetches 12h of 1-minute K-lines (so all 8 timeframes M1/MICRO ~ D1 warm up completely)
 * and strictly causal H1/H4/D1 historical warmup bars (closeTimeUtc <= firstTickUtc).
 */
public final class FreeYahooMarketSyncer {
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy.MM.dd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record YahooMeta(String yahooSymbol, double spreadPrice, int decimals) {}
    private record OhlcBar(long openSec, double open, double high, double low, double close, long volume) {}

    private static final Map<String, YahooMeta> SYMBOL_MAP = Map.ofEntries(
            Map.entry("XAUUSD", new YahooMeta("GC=F", 0.20, 2)),
            Map.entry("XAGUSD", new YahooMeta("SI=F", 0.025, 3)),
            Map.entry("EURUSD", new YahooMeta("EURUSD=X", 0.00008, 5)),
            Map.entry("GBPUSD", new YahooMeta("GBPUSD=X", 0.00012, 5)),
            Map.entry("USDJPY", new YahooMeta("JPY=X", 0.008, 3)),
            Map.entry("AUDUSD", new YahooMeta("AUDUSD=X", 0.00010, 5)),
            Map.entry("USDCAD", new YahooMeta("CAD=X", 0.00012, 5)),
            Map.entry("USDCHF", new YahooMeta("CHF=X", 0.00012, 5)),
            Map.entry("NZDUSD", new YahooMeta("NZDUSD=X", 0.00014, 5)),
            Map.entry("EURJPY", new YahooMeta("EURJPY=X", 0.012, 3)),
            Map.entry("GBPJPY", new YahooMeta("GBPJPY=X", 0.015, 3)),
            Map.entry("EURGBP", new YahooMeta("EURGBP=X", 0.00010, 5))
    );

    private final HttpClient httpClient;

    public FreeYahooMarketSyncer() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL);
        String proxyUrl = firstNonBlank(
                System.getenv("HTTPS_PROXY"),
                System.getenv("https_proxy"),
                System.getenv("HTTP_PROXY"),
                System.getenv("http_proxy")
        );
        if (proxyUrl != null) {
            try {
                URI uri = URI.create(proxyUrl.contains("://") ? proxyUrl : "http://" + proxyUrl);
                if (uri.getHost() != null && uri.getPort() > 0) {
                    builder.proxy(ProxySelector.of(new InetSocketAddress(uri.getHost(), uri.getPort())));
                }
            } catch (Exception ignored) {
                // Fall back to direct connection
            }
        }
        this.httpClient = builder.build();
    }

    public Map<String, Object> syncSymbols(
            List<String> symbols,
            Path tickDir,
            Path warmupDir,
            int totalMinutes,
            int warmupCacheSec
    ) {
        long t0 = System.currentTimeMillis();
        List<String> valid = symbols.stream()
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .filter(SYMBOL_MAP::containsKey)
                .distinct()
                .toList();

        Map<String, Object> details = new LinkedHashMap<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, Math.max(1, valid.size())))) {
            List<CompletableFuture<Map.Entry<String, Map<String, Object>>>> futures = new ArrayList<>();
            for (String sym : valid) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    Map<String, Object> info = new LinkedHashMap<>();
                    try {
                        YahooMeta meta = SYMBOL_MAP.get(sym);
                        List<OhlcBar> m1All = fetchOhlc(meta.yahooSymbol(), "1d", "1m");
                        if (m1All.isEmpty()) {
                            info.put("ok", false);
                            info.put("error", "No 1m bars returned");
                            return Map.entry(sym, info);
                        }
                        long latestSec = m1All.get(m1All.size() - 1).openSec();
                        long cutoff = latestSec - totalMinutes * 60L;
                        List<OhlcBar> window = m1All.stream().filter(b -> b.openSec() >= cutoff).toList();
                        long firstTickUtc = window.get(0).openSec() + 2L;

                        int ticks = writeMt5Ticks(tickDir.resolve(sym + ".csv"), window, meta.spreadPrice(), meta.decimals());

                        boolean refreshedWarmup = false;
                        if (warmupDir != null && !warmupFresh(warmupDir, sym, warmupCacheSec)) {
                            List<OhlcBar> h1All = fetchOhlc(meta.yahooSymbol(), "1mo", "1h");
                            List<OhlcBar> h1Seed = tail(h1All.stream().filter(b -> b.openSec() + 3600L <= firstTickUtc).toList(), 60);
                            List<OhlcBar> h4Seed = tail(aggregateH4(h1All).stream().filter(b -> b.openSec() + 14400L <= firstTickUtc).toList(), 40);
                            List<OhlcBar> d1All = fetchOhlc(meta.yahooSymbol(), "3mo", "1d");
                            List<OhlcBar> d1Seed = tail(d1All.stream().filter(b -> b.openSec() + 86400L <= firstTickUtc).toList(), 40);

                            writeBarCsv(warmupDir.resolve(sym + "_H1.csv"), h1Seed, meta.decimals());
                            writeBarCsv(warmupDir.resolve(sym + "_H4.csv"), h4Seed, meta.decimals());
                            writeBarCsv(warmupDir.resolve(sym + "_D1.csv"), d1Seed, meta.decimals());
                            refreshedWarmup = true;
                        }

                        info.put("ok", true);
                        info.put("m1Bars", window.size());
                        info.put("ticks", ticks);
                        info.put("lastUtcIso", Instant.ofEpochSecond(latestSec).toString());
                        info.put("lastClose", window.get(window.size() - 1).close());
                        info.put("warmupRefreshed", refreshedWarmup);
                    } catch (Exception ex) {
                        info.put("ok", false);
                        info.put("error", ex.getMessage());
                    }
                    return Map.entry(sym, info);
                }, pool));
            }
            for (CompletableFuture<Map.Entry<String, Map<String, Object>>> f : futures) {
                Map.Entry<String, Map<String, Object>> entry = f.join();
                details.put(entry.getKey(), entry.getValue());
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("provider", "YahooFinanceFreeAPI");
        summary.put("syncedAtUtcMs", System.currentTimeMillis());
        summary.put("elapsedMs", System.currentTimeMillis() - t0);
        summary.put("symbols", details);
        return summary;
    }

    private List<OhlcBar> fetchOhlc(String yahooSymbol, String range, String interval) throws IOException, InterruptedException {
        String url = "https://query1.finance.yahoo.com/v8/finance/chart/" + yahooSymbol
                + "?range=" + range + "&interval=" + interval;
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "Mozilla/5.0")
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("Yahoo API HTTP " + resp.statusCode() + " for " + yahooSymbol);
        }
        JsonNode root = MAPPER.readTree(resp.body());
        JsonNode res = root.path("chart").path("result").get(0);
        if (res == null || res.isMissingNode()) {
            return List.of();
        }
        JsonNode tsArr = res.path("timestamp");
        JsonNode quote = res.path("indicators").path("quote").get(0);
        JsonNode opens = quote.path("open");
        JsonNode highs = quote.path("high");
        JsonNode lows = quote.path("low");
        JsonNode closes = quote.path("close");
        JsonNode volumes = quote.path("volume");

        List<OhlcBar> bars = new ArrayList<>();
        int n = tsArr.size();
        for (int i = 0; i < n; i++) {
            if (tsArr.get(i).isNull() || opens.get(i).isNull() || highs.get(i).isNull()
                    || lows.get(i).isNull() || closes.get(i).isNull()) {
                continue;
            }
            double o = opens.get(i).asDouble();
            double h = highs.get(i).asDouble();
            double l = lows.get(i).asDouble();
            double c = closes.get(i).asDouble();
            if (o <= 0 || h <= 0 || l <= 0 || c <= 0) continue;
            long vol = (volumes != null && !volumes.isMissingNode() && i < volumes.size() && !volumes.get(i).isNull())
                    ? Math.max(0L, volumes.get(i).asLong())
                    : 0L;
            double hi = Math.max(Math.max(o, c), Math.max(h, l));
            double lo = Math.min(Math.min(o, c), Math.min(h, l));
            bars.add(new OhlcBar(tsArr.get(i).asLong(), o, hi, lo, c, vol));
        }
        bars.sort(Comparator.comparingLong(OhlcBar::openSec));
        return bars;
    }

    private static List<OhlcBar> aggregateH4(List<OhlcBar> h1Bars) {
        TreeMap<Long, double[]> buckets = new TreeMap<>();
        for (OhlcBar b : h1Bars) {
            long k = (b.openSec() / 14400L) * 14400L;
            double[] cur = buckets.get(k);
            if (cur == null) {
                buckets.put(k, new double[]{b.open(), b.high(), b.low(), b.close(), b.volume()});
            } else {
                cur[1] = Math.max(cur[1], b.high());
                cur[2] = Math.min(cur[2], b.low());
                cur[3] = b.close();
                cur[4] += b.volume();
            }
        }
        List<OhlcBar> out = new ArrayList<>(buckets.size());
        for (Map.Entry<Long, double[]> e : buckets.entrySet()) {
            double[] v = e.getValue();
            out.add(new OhlcBar(e.getKey(), v[0], v[1], v[2], v[3], Math.round(v[4])));
        }
        return out;
    }

    private static int writeMt5Ticks(Path path, List<OhlcBar> m1Bars, double spreadPrice, int decimals) throws IOException {
        String fmt = "%." + decimals + "f";
        double halfSp = spreadPrice * 0.5;
        int[] offsets = {2, 8, 14, 20, 26, 32, 38, 44, 50, 56};
        StringBuilder sb = new StringBuilder(m1Bars.size() * 480);
        sb.append("<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n");
        int count = 0;
        for (OhlcBar b : m1Bars) {
            double o = b.open(), h = b.high(), l = b.low(), c = b.close();
            double[] wp = c >= o
                    ? new double[]{o, (o + l) * 0.5, l, l + (h - l) * 0.25, l + (h - l) * 0.50, l + (h - l) * 0.72, h, h - (h - c) * 0.4, c, c}
                    : new double[]{o, (o + h) * 0.5, h, h - (h - l) * 0.25, h - (h - l) * 0.50, h - (h - l) * 0.72, l, l + (c - l) * 0.4, c, c};
            long perTickVol = b.volume() > 0 ? Math.max(1L, Math.round(b.volume() / (double) offsets.length)) : 0L;
            for (int i = 0; i < offsets.length; i++) {
                Instant brokerInst = toBrokerUsDstEet(b.openSec() + offsets[i]);
                double bid = wp[i] - halfSp;
                double ask = wp[i] + halfSp;
                sb.append(DATE_FMT.format(brokerInst)).append('\t')
                        .append(TIME_FMT.format(brokerInst)).append(".000\t")
                        .append(String.format(Locale.US, fmt, bid)).append('\t')
                        .append(String.format(Locale.US, fmt, ask)).append("\t\t").append(perTickVol).append('\n');
                count++;
            }
        }
        atomicWrite(path, sb.toString());
        return count;
    }

    private static void writeBarCsv(Path path, List<OhlcBar> bars, int decimals) throws IOException {
        String fmt = "%." + decimals + "f";
        StringBuilder sb = new StringBuilder(bars.size() * 64);
        sb.append("DATE,TIME,OPEN,HIGH,LOW,CLOSE,TICKVOL\n");
        for (OhlcBar b : bars) {
            Instant brokerInst = toBrokerUsDstEet(b.openSec());
            long barVol = b.volume() > 0 ? b.volume() : 200L;
            sb.append(DATE_FMT.format(brokerInst)).append(',')
                    .append(TIME_FMT.format(brokerInst)).append(',')
                    .append(String.format(Locale.US, fmt, b.open())).append(',')
                    .append(String.format(Locale.US, fmt, b.high())).append(',')
                    .append(String.format(Locale.US, fmt, b.low())).append(',')
                    .append(String.format(Locale.US, fmt, b.close())).append(',').append(barVol).append('\n');
        }
        atomicWrite(path, sb.toString());
    }

    private static void atomicWrite(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = path.getParent().resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean warmupFresh(Path warmupDir, String sym, int maxAgeSec) {
        if (maxAgeSec <= 0) return false;
        long now = System.currentTimeMillis();
        for (String tf : List.of("H1", "H4", "D1")) {
            Path p = warmupDir.resolve(sym + "_" + tf + ".csv");
            try {
                if (!Files.exists(p) || (now - Files.getLastModifiedTime(p).toMillis()) > maxAgeSec * 1000L) {
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    private static Instant toBrokerUsDstEet(long utcSec) {
        ZonedDateTime utc = Instant.ofEpochSecond(utcSec).atZone(ZoneOffset.UTC);
        int offsetH = isUsDst(utc) ? 3 : 2;
        return Instant.ofEpochSecond(utcSec + offsetH * 3600L);
    }

    private static boolean isUsDst(ZonedDateTime utc) {
        int year = utc.getYear();
        ZonedDateTime mar1 = ZonedDateTime.of(year, 3, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        int marDow = mar1.getDayOfWeek().getValue() % 7; // Sunday = 0
        ZonedDateTime dstStart = mar1.plusDays((7 - marDow) % 7 + 7).plusHours(7);
        ZonedDateTime nov1 = ZonedDateTime.of(year, 11, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        int novDow = nov1.getDayOfWeek().getValue() % 7;
        ZonedDateTime dstEnd = nov1.plusDays((7 - novDow) % 7).plusHours(6);
        return !utc.isBefore(dstStart) && utc.isBefore(dstEnd);
    }

    private static <T> List<T> tail(List<T> list, int n) {
        return list.size() <= n ? list : list.subList(list.size() - n, list.size());
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }
}
