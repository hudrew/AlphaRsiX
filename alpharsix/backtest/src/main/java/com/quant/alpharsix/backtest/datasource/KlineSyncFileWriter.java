package com.quant.alpharsix.backtest.datasource;

import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.TickProvenance;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.common.util.UtcFormatters;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Single-source K-line sync, atomic MT5 tick/bar CSV file writing, causal warmup aggregation,
 * broker clock conversion, and spread/format resolution extracted from {@link KlineDataSourceManager}
 * (Architecture Refactoring Plan P2-2).
 */
final class KlineSyncFileWriter {

    private static final DateTimeFormatter DATE_FMT = UtcFormatters.UTC_MT5_DATE;
    private static final DateTimeFormatter TIME_FMT = UtcFormatters.UTC_MT5_TIME;

    private record SymbolFormatMeta(double spreadPrice, int decimals) {}
    private record SpreadSelection(double price, String source) {}

    private KlineSyncFileWriter() {}

    static Map<String, Object> syncWithSingleSource(
            KlineDataSourceAdapters adapters,
            InstrumentRegistry instrumentRegistry,
            Path defaultTickDir,
            Map<String, KlineDataSourceManager.SourceHealthState> healthStates,
            boolean marketOpen,
            KlineDataSourceConfig.SourceEntry source,
            List<String> symbols,
            Path targetTickDir,
            Path targetWarmupDir,
            int totalMinutes,
            int warmupCacheSec,
            int failureThreshold,
            int maxStaleSec
    ) {
        long t0 = System.currentTimeMillis();
        List<String> normalized = symbols.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .distinct()
                .toList();

        KlineDataSourceAdapter adapter = adapters.require(source.getType());
        Map<String, Map<String, Object>> details = new LinkedHashMap<>();
        int okCount = 0;

        if ("LOCAL_CSV".equals(source.getType())) {
            for (String sym : normalized) {
                Map<String, Object> info = new LinkedHashMap<>();
                Path csv = defaultTickDir != null ? defaultTickDir.resolve(sym + ".csv") : null;
                if (csv != null && Files.exists(csv)) {
                    try {
                        long size = Files.size(csv);
                        info.put("ok", size > 0);
                        info.put("localReuse", true);
                        info.put("fileSizeBytes", size);
                        info.put("lastUtcIso", Files.getLastModifiedTime(csv).toInstant().toString());
                        if (size > 0) okCount++;
                    } catch (IOException ex) {
                        info.put("ok", false);
                        info.put("error", ex.getMessage());
                    }
                } else {
                    info.put("ok", false);
                    info.put("error", "本地 CSV 不存在: " + sym + ".csv");
                }
                if (Boolean.TRUE.equals(info.get("ok"))) {
                    info.put("tickProvenance", TickProvenance.UNKNOWN.name());
                }
                details.put(sym, info);
            }
        } else {
            try (ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, Math.max(1, normalized.size())))) {
                List<CompletableFuture<Map.Entry<String, Map<String, Object>>>> futures = new ArrayList<>();
                for (String sym : normalized) {
                    futures.add(CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> info = new LinkedHashMap<>();
                        try {
                            SymbolFormatMeta fmt = resolveFormatMeta(instrumentRegistry, sym);
                            List<KlineBar> m1All = adapter.fetchOhlc(source, sym, "1m", Math.max(totalMinutes + 60, 780));
                            if (m1All == null || m1All.isEmpty()) {
                                info.put("ok", false);
                                info.put("error", "未返回 1m K 线数据");
                                return Map.entry(sym, info);
                            }
                            long latestSec = m1All.get(m1All.size() - 1).openSec();
                            Instant lastBar = Instant.ofEpochSecond(latestSec);
                            Instant receivedAt = Instant.now();
                            info.put("lastUtcIso", lastBar.toString());
                            if (latestSec <= 0 || lastBar.isAfter(receivedAt)) {
                                info.put("ok", false);
                                info.put("status", "INVALID_TIMESTAMP");
                                return Map.entry(sym, info);
                            }
                            if (marketOpen && maxStaleSec > 0 && lastBar.isBefore(receivedAt.minusSeconds(maxStaleSec))) {
                                info.put("ok", false);
                                info.put("status", "STALE");
                                info.put("error", "最新 M1 超出行情时效阈值");
                                return Map.entry(sym, info);
                            }
                            long cutoff = latestSec - totalMinutes * 60L;
                            List<KlineBar> window = m1All.stream().filter(b -> b.openSec() >= cutoff).toList();
                            if (window.isEmpty()) {
                                window = m1All;
                            }
                            long firstTickUtc = window.get(0).openSec() + 2L;

                            SpreadSelection spread = liveSpread(adapters, source, sym, fmt.spreadPrice(), maxStaleSec);
                            int ticks = writeMt5Ticks(targetTickDir.resolve(sym + ".csv"), window, spread.price(), fmt.decimals());
                            if (targetWarmupDir != null) {
                                String key = warmupSourceKey(source, sym);
                                Path scoped = targetWarmupDir.resolve(key);
                                List<String> frames = syncWarmup(adapter, source, sym, scoped, warmupCacheSec,
                                        firstTickUtc, fmt.decimals(), info);
                                info.put("warmupSourceKey", key);
                                info.put("warmupFrames", frames);
                                info.put("firstTickUtcMs", firstTickUtc * 1000L);
                            }

                            info.put("ok", true);
                            info.put("tickProvenance", TickProvenance.SYNTHETIC_FROM_M1.name());
                            info.put("m1Bars", window.size());
                            info.put("ticks", ticks);
                            info.put("lastClose", window.get(window.size() - 1).close());
                            info.put("spreadSource", spread.source());
                            info.put("spreadPrice", spread.price());
                        } catch (Exception ex) {
                            info.put("ok", false);
                            info.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
                        }
                        return Map.entry(sym, info);
                    }, pool));
                }
                for (CompletableFuture<Map.Entry<String, Map<String, Object>>> f : futures) {
                    Map.Entry<String, Map<String, Object>> entry = f.join();
                    if (Boolean.TRUE.equals(entry.getValue().get("ok"))) {
                        okCount++;
                    }
                    details.put(entry.getKey(), entry.getValue());
                }
            }
        }

        details.values().forEach(row -> {
            row.put("sourceId", source.getId());
            row.put("sourceName", source.getName());
            row.putIfAbsent("status", !Boolean.TRUE.equals(row.get("ok")) ? "UNAVAILABLE"
                    : Boolean.TRUE.equals(row.get("localReuse")) ? "OFFLINE"
                    : marketOpen ? "LIVE" : "MARKET_CLOSED");
        });
        long oldestBarUtcMs = details.values().stream()
                .filter(row -> Boolean.TRUE.equals(row.get("ok")) && !Boolean.TRUE.equals(row.get("localReuse")))
                .map(row -> row.get("lastUtcIso"))
                .filter(Objects::nonNull)
                .mapToLong(value -> KlineDataSourceHealthMonitor.parseIsoUtcMs(value.toString()))
                .filter(value -> value > 0).min().orElse(0L);
        long elapsed = System.currentTimeMillis() - t0;
        KlineDataSourceManager.SourceHealthState hs = healthStates.computeIfAbsent(
                source.getId(), k -> new KlineDataSourceManager.SourceHealthState());
        boolean syncOk = okCount > 0;
        String syncMsg = syncOk
                ? "同步成功 (" + okCount + "/" + normalized.size() + " 品种)"
                : "同步失败 (0/" + normalized.size() + " 品种成功)";
        hs.recordSyncOutcome(syncOk, elapsed, syncMsg, failureThreshold, source.isEnabled(), oldestBarUtcMs);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("sourceId", source.getId());
        summary.put("sourceName", source.getName());
        summary.put("sourceType", source.getType());
        summary.put("tickProvenance", ("LOCAL_CSV".equals(source.getType())
                ? TickProvenance.UNKNOWN : TickProvenance.SYNTHETIC_FROM_M1).name());
        summary.put("provider", source.getName());
        summary.put("maxStaleSec", maxStaleSec);
        summary.put("syncedAtUtcMs", System.currentTimeMillis());
        summary.put("elapsedMs", elapsed);
        summary.put("okCount", okCount);
        summary.put("totalCount", normalized.size());
        summary.put("symbols", details);
        return summary;
    }

    static SymbolFormatMeta resolveFormatMeta(InstrumentRegistry registry, String sym) {
        InstrumentSpec spec = registry != null ? registry.find(sym) : null;
        if (spec != null) {
            double pip = spec.pipSize();
            int decimals = pip >= 0.05 ? 2 : (pip >= 0.005 ? 3 : 5);
            double spreadPrice = Math.max(pip * Math.max(0.8, spec.defaultSlippageNormalPips() * 0.5), pip * 0.5);
            return new SymbolFormatMeta(spreadPrice, decimals);
        }
        return inferFormatMeta(sym);
    }

    private static SymbolFormatMeta inferFormatMeta(String sym) {
        if (sym.endsWith("JPY")) return new SymbolFormatMeta(0.012, 3);
        if (sym.startsWith("XAU")) return new SymbolFormatMeta(0.20, 2);
        if (sym.startsWith("XAG")) return new SymbolFormatMeta(0.025, 3);
        return new SymbolFormatMeta(0.00012, 5);
    }

    private static SpreadSelection liveSpread(
            KlineDataSourceAdapters adapters,
            KlineDataSourceConfig.SourceEntry source,
            String symbol,
            double configured,
            int maxStaleSec
    ) {
        if ("MT5_LOCAL".equals(source.getType()) && adapters.mt5LocalQuoteStore() != null) {
            String mapped = KlineDataSourceAdapters.mt5Symbol(source, symbol);
            var quote = adapters.mt5LocalQuoteStore().getQuote(mapped);
            long now = System.currentTimeMillis();
            int ageLimit = maxStaleSec > 0 ? maxStaleSec : 300;
            if (quote != null && quote.updatedAtUtcMs() > 0 && quote.updatedAtUtcMs() <= now
                    && now - quote.updatedAtUtcMs() <= ageLimit * 1000L
                    && Double.isFinite(quote.spreadPrice()) && quote.spreadPrice() > 0) {
                return new SpreadSelection(quote.spreadPrice(), "MT5_QUOTE");
            }
        }
        return new SpreadSelection(configured, "CONFIG_DEFAULT");
    }

    private static List<KlineBar> aggregateH4(List<KlineBar> h1Bars) {
        TreeMap<Long, double[]> buckets = new TreeMap<>();
        for (KlineBar b : h1Bars) {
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
        List<KlineBar> out = new ArrayList<>(buckets.size());
        for (Map.Entry<Long, double[]> e : buckets.entrySet()) {
            double[] v = e.getValue();
            out.add(new KlineBar(e.getKey(), v[0], v[1], v[2], v[3], Math.round(v[4])));
        }
        return out;
    }

    private static int writeMt5Ticks(Path path, List<KlineBar> m1Bars, double spreadPrice, int decimals) throws IOException {
        String fmt = "%." + decimals + "f";
        double halfSp = spreadPrice * 0.5;
        int[] offsets = {2, 8, 14, 20, 26, 32, 38, 44, 50, 56};
        StringBuilder sb = new StringBuilder(m1Bars.size() * 480);
        sb.append("<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n");
        int count = 0;
        for (KlineBar b : m1Bars) {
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

    private static void writeBarCsv(Path path, List<KlineBar> bars, int decimals) throws IOException {
        String fmt = "%." + decimals + "f";
        StringBuilder sb = new StringBuilder(bars.size() * 64);
        sb.append("DATE,TIME,OPEN,HIGH,LOW,CLOSE,TICKVOL\n");
        for (KlineBar b : bars) {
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

    private static String warmupSourceKey(KlineDataSourceConfig.SourceEntry source, String symbol) {
        return CryptoHashUtils.sha256Hex(String.join("\n", source.getId(), source.getType(), source.getBaseUrl(),
                symbol, source.getSymbolOverrides().getOrDefault(symbol, "")));
    }

    private static List<String> syncWarmup(
            KlineDataSourceAdapter adapter,
            KlineDataSourceConfig.SourceEntry source,
            String symbol,
            Path dir,
            int maxAge,
            long firstTickUtc,
            int decimals,
            Map<String, Object> info
    ) {
        List<String> frames = new ArrayList<>();
        if (warmupFresh(dir, symbol, maxAge)) {
            info.put("warmupRefreshed", false);
            return List.of("H1", "H4", "D1");
        }
        try {
            List<KlineBar> h1 = adapter.fetchOhlc(source, symbol, "1h", 300);
            addWarmup(dir, symbol, "H1", h1, 3600L, firstTickUtc, 60, decimals, frames);
            addWarmup(dir, symbol, "H4", aggregateH4(h1), 14400L, firstTickUtc, 40, decimals, frames);
        } catch (Exception ex) {
            info.put("warmupWarning", "H1/H4 预热当前不可用");
        }
        try {
            List<KlineBar> d1 = adapter.fetchOhlc(source, symbol, "1d", 90);
            addWarmup(dir, symbol, "D1", d1, 86400L, firstTickUtc, 40, decimals, frames);
        } catch (Exception ex) {
            info.put("warmupWarning", frames.isEmpty() ? "高周期预热当前不可用" : "部分高周期预热当前不可用");
        }
        info.put("warmupRefreshed", !frames.isEmpty());
        return List.copyOf(frames);
    }

    private static void addWarmup(
            Path dir,
            String symbol,
            String tf,
            List<KlineBar> bars,
            long seconds,
            long firstTickUtc,
            int limit,
            int decimals,
            List<String> frames
    ) throws IOException {
        List<KlineBar> seeds = tail(bars.stream().filter(b -> b.openSec() + seconds <= firstTickUtc).toList(), limit);
        if (seeds.isEmpty()) return;
        Files.createDirectories(dir);
        writeBarCsv(dir.resolve(symbol + "_" + tf + ".csv"), seeds, decimals);
        frames.add(tf);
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
        int marDow = mar1.getDayOfWeek().getValue() % 7;
        ZonedDateTime dstStart = mar1.plusDays((7 - marDow) % 7 + 7).plusHours(7);
        ZonedDateTime nov1 = ZonedDateTime.of(year, 11, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        int novDow = nov1.getDayOfWeek().getValue() % 7;
        ZonedDateTime dstEnd = nov1.plusDays((7 - novDow) % 7).plusHours(6);
        return !utc.isBefore(dstStart) && utc.isBefore(dstEnd);
    }

    private static <T> List<T> tail(List<T> list, int n) {
        return list.size() <= n ? list : list.subList(list.size() - n, list.size());
    }
}
