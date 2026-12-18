package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.util.JsonYamlMappers;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Immutable prediction snapshots and separately persisted outcomes. Never feeds execution or live weights. */
public final class ForecastAccuracyTracker {
    private static final System.Logger LOG = System.getLogger(ForecastAccuracyTracker.class.getName());
    private static final String LEDGER = "forecast_ledger.jsonl";
    private static final ObjectMapper JSON = JsonYamlMappers.prettyJson();
    private static final long MINUTE_MS = 60_000;
    private static final long MAX_HORIZON_MS = 7 * 24 * 60 * MINUTE_MS;
    private static final int MAX_RECORDS = 20_000;
    private static final int MAX_OBSERVATIONS = 10_082;
    private static final long MAX_FILE_BYTES = 32_000_000;
    private static final Object[] LOCKS = new Object[32];

    static {
        for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new Object();
    }

    private final Path directory;
    private final AtomicBoolean capacityWarned = new AtomicBoolean();

    public ForecastAccuracyTracker(Path outputDir) {
        directory = Objects.requireNonNull(outputDir).toAbsolutePath().normalize();
    }

    public record Forecast(String symbol, long createdAtUtcMs, long evalHorizonMs,
                           double entryPrice, Double spreadPips, Double slippagePips, Double pipSize,
                           String predictedBias, double probBull, double probBear, double probChop,
                           Double keyResistance, Double keySupport, String sourceType,
                           String session, String eventType, String modelSource) {
        public Forecast {
            symbol = label(symbol, false);
            if (!symbol.matches("[A-Z0-9][A-Z0-9._-]{1,23}")
                    || createdAtUtcMs <= 0 || createdAtUtcMs > Long.MAX_VALUE - MAX_HORIZON_MS
                    || evalHorizonMs < MINUTE_MS || evalHorizonMs > MAX_HORIZON_MS || !price(entryPrice)
                    || !nonNegative(spreadPips) || !nonNegative(slippagePips)
                    || !optionalPrice(pipSize) || !optionalPrice(keyResistance) || !optionalPrice(keySupport)
                    || !probability(probBull) || !probability(probBear) || !probability(probChop)
                    || Math.abs(probBull + probBear + probChop - 1) > 1e-6) {
                throw new IllegalArgumentException("Invalid forecast snapshot");
            }
            predictedBias = switch (label(predictedBias, false)) {
                case "BULL", "BULLISH" -> "BULL";
                case "BEAR", "BEARISH" -> "BEAR";
                case "CHOP", "NEUTRAL" -> "CHOP";
                default -> throw new IllegalArgumentException("Unknown predicted bias");
            };
            sourceType = label(sourceType, true);
            session = label(session, true);
            eventType = label(eventType, true);
            modelSource = label(modelSource, true);
        }
    }

    /**
     * Completed, UTC-minute-aligned M1 OHLC. verifiedReal is a provenance attestation by the caller:
     * synthetic / unknown / quote bars generated from M1 must not set it.
     */
    public record ObservedBar(long closeUtcMs, double high, double low, double close, boolean verifiedReal) {}

    public record Snapshot(String forecastId, Forecast forecast) {}

    public enum LevelResult { NOT_TOUCHED, REVERSAL, BREAKOUT_CONTINUED, INCONCLUSIVE }

    public record Outcome(String forecastId, long maturityBarCloseUtcMs, double closePrice,
                          String actualBias, Boolean directionHit, Double brierScore,
                          LevelResult resistance, LevelResult support) {}

    public record ReliabilityBin(int bin, int samples, double meanProbability, double observedFrequency) {}

    public record Metrics(int forecasts, int observed, int pending, int costVerified, int costUnverified,
                          Double directionHitRate, Double brierScore,
                          int levelTouched, int levelReversals, int levelBreakouts, int levelInconclusive,
                          Map<String, List<ReliabilityBin>> reliability) {}

    public record Summary(Metrics overall, Map<String, Metrics> bySymbol, Map<String, Metrics> bySession,
                          Map<String, Metrics> byEventType, Map<String, Metrics> byModelSource,
                          Map<String, Metrics> bySourceType) {}

    /** Identity includes issue time, horizon and dimensions, but never mutable prediction values. */
    public boolean record(Forecast forecast) throws IOException {
        return record(forecast, null);
    }

    /** One immutable original per publisher-provided logical issuance scope. */
    public boolean record(Forecast forecast, String scopeKey) throws IOException {
        return recordBatch(List.of(new Issuance(forecast, scopeKey))) == 1;
    }

    public record Issuance(Forecast forecast, String scopeKey) {
        public Issuance {
            Objects.requireNonNull(forecast);
            if (scopeKey != null && !scopeKey.matches("[A-Za-z0-9][A-Za-z0-9_.:@+/-]{0,191}")) {
                throw new IllegalArgumentException("Invalid forecast scope key");
            }
        }
    }

    /** One atomic publish for a complete refresh; duplicates never replace the first snapshot. */
    public int recordBatch(List<Issuance> entries) throws IOException {
        var batch = List.copyOf(entries);
        if (batch.isEmpty()) return 0;
        return withLock(() -> {
            Map<String, Snapshot> rows = snapshots();
            int before = rows.size();
            for (Issuance entry : batch) {
                String key = id(entry.forecast(), entry.scopeKey());
                if (rows.containsKey(key)) continue;
                if (rows.size() >= MAX_RECORDS) throw new IOException("Forecast ledger capacity reached");
                rows.put(key, new Snapshot(key, entry.forecast()));
            }
            if (rows.size() != before) write(LEDGER, rows.values());
            long bytes = Files.size(directory.resolve(LEDGER));
            if ((rows.size() >= MAX_RECORDS * 9 / 10 || bytes >= MAX_FILE_BYTES * 9 / 10)
                    && capacityWarned.compareAndSet(false, true)) {
                LOG.log(System.Logger.Level.WARNING,
                        "Forecast ledger approaching capacity: {0}/{1} records, {2}/{3} bytes",
                        rows.size(), MAX_RECORDS, bytes, MAX_FILE_BYTES);
            }
            return rows.size() - before;
        });
    }

    /** The observation provider is not called until maturity and is never invoked under the file lock. */
    public int settle(long nowUtcMs, Function<Forecast, List<ObservedBar>> observations) throws IOException {
        Objects.requireNonNull(observations);
        List<Snapshot> pending = withLock(() -> {
            var prior = outcomes();
            return snapshots().values().stream().filter(row ->
                    nowUtcMs >= row.forecast.createdAtUtcMs + row.forecast.evalHorizonMs
                            && !prior.containsKey(row.forecastId)).toList();
        });
        List<Outcome> eligible = new ArrayList<>();
        for (Snapshot row : pending) {
            Outcome outcome = evaluate(row, observations.apply(row.forecast));
            if (outcome != null) eligible.add(outcome);
        }
        if (eligible.isEmpty()) return 0;
        return withLock(() -> {
            Map<String, Outcome> rows = outcomes();
            int before = rows.size();
            eligible.forEach(row -> rows.putIfAbsent(row.forecastId, row));
            if (rows.size() != before) write("forecast_outcomes.jsonl", rows.values());
            return rows.size() - before;
        });
    }

    public Summary summary() throws IOException {
        // Each file is atomically published; read outcomes first so concurrent appends stay monotonic.
        var outcomes = outcomes();
        var overall = new Stats();
        Map<String, Stats> symbol = new TreeMap<>(), session = new TreeMap<>(), event = new TreeMap<>(),
                model = new TreeMap<>(), source = new TreeMap<>();
        for (Snapshot row : snapshots().values()) {
            var f = row.forecast;
            var outcome = outcomes.get(row.forecastId);
            overall.add(f, outcome);
            add(symbol, f.symbol, f, outcome);
            add(session, f.session, f, outcome);
            add(event, f.eventType, f, outcome);
            add(model, f.modelSource, f, outcome);
            add(source, f.sourceType, f, outcome);
        }
        return new Summary(overall.metrics(), freeze(symbol), freeze(session), freeze(event),
                freeze(model), freeze(source));
    }

    private static Outcome evaluate(Snapshot row, List<ObservedBar> observed) {
        if (observed == null || observed.size() > MAX_OBSERVATIONS) return null;
        Forecast f = row.forecast;
        // Exclude a partially elapsed issuance bar, and never extend beyond the registered horizon.
        long first = Math.ceilDiv(f.createdAtUtcMs, MINUTE_MS) * MINUTE_MS + MINUTE_MS;
        long last = ((f.createdAtUtcMs + f.evalHorizonMs) / MINUTE_MS) * MINUTE_MS;
        if (first > last) return null;
        Map<Long, ObservedBar> byClose = new TreeMap<>();
        for (ObservedBar bar : observed) {
            if (bar == null) return null;
            if (bar.closeUtcMs < first || bar.closeUtcMs > last) continue;
            if (!bar.verifiedReal || bar.closeUtcMs % MINUTE_MS != 0 || !price(bar.high)
                    || !price(bar.low) || !price(bar.close) || bar.low > bar.close || bar.close > bar.high) return null;
            ObservedBar prior = byClose.putIfAbsent(bar.closeUtcMs, bar);
            if (prior != null && !prior.equals(bar)) return null;
        }
        if (byClose.size() != (last - first) / MINUTE_MS + 1) return null;
        double close = byClose.get(last).close;
        double cost = f.spreadPips == null || f.slippagePips == null || f.pipSize == null
                ? Double.NaN : (f.spreadPips + f.slippagePips) * f.pipSize;
        double move = close - f.entryPrice;
        String actual = Double.isFinite(cost) ? (move > cost ? "BULL" : move < -cost ? "BEAR" : "CHOP") : null;
        return new Outcome(row.forecastId, last, close, actual,
                actual == null ? null : actual.equals(f.predictedBias),
                actual == null ? null : sq(f.probBull - binary(actual, "BULL"))
                        + sq(f.probBear - binary(actual, "BEAR")) + sq(f.probChop - binary(actual, "CHOP")),
                level(byClose, f.keyResistance, f.pipSize, true),
                level(byClose, f.keySupport, f.pipSize, false));
    }

    private static LevelResult level(Map<Long, ObservedBar> bars, Double level, Double pip, boolean resistance) {
        if (level == null || pip == null) return null;
        // One-pip band and two consecutive post-touch confirmation closes; no within-bar order assumed.
        boolean touched = false;
        int streak = 0;
        int side = 0;
        for (ObservedBar bar : bars.values()) {
            if (!touched) {
                if (bar.low <= level + pip && bar.high >= level - pip) touched = true;
                continue;
            }
            int next = bar.close > level + pip ? 1 : bar.close < level - pip ? -1 : 0;
            streak = next == 0 ? 0 : next == side ? streak + 1 : 1;
            side = next;
            if (streak >= 2) {
                return (side > 0) == resistance ? LevelResult.BREAKOUT_CONTINUED : LevelResult.REVERSAL;
            }
        }
        return touched ? LevelResult.INCONCLUSIVE : LevelResult.NOT_TOUCHED;
    }

    private static final class Stats {
        int total, observed, cost, hits, touched, reversals, breakouts, inconclusive;
        double brier;
        final int[][] count = new int[3][10];
        final double[][] predicted = new double[3][10];
        final int[][] actual = new int[3][10];
        static final List<String> CLASSES = List.of("BULL", "BEAR", "CHOP");

        void add(Forecast f, Outcome o) {
            total++;
            if (o == null) return;
            observed++;
            tally(o.resistance);
            tally(o.support);
            if (o.actualBias == null) return;
            cost++;
            if (Boolean.TRUE.equals(o.directionHit)) hits++;
            brier += o.brierScore;
            double[] p = {f.probBull, f.probBear, f.probChop};
            for (int i = 0; i < p.length; i++) {
                int bin = Math.min(9, (int) (p[i] * 10));
                count[i][bin]++;
                predicted[i][bin] += p[i];
                actual[i][bin] += binary(o.actualBias, CLASSES.get(i));
            }
        }

        private void tally(LevelResult result) {
            if (result == null || result == LevelResult.NOT_TOUCHED) return;
            touched++;
            switch (result) {
                case REVERSAL -> reversals++;
                case BREAKOUT_CONTINUED -> breakouts++;
                case INCONCLUSIVE -> inconclusive++;
                default -> throw new IllegalStateException("Unexpected level result");
            }
        }

        Metrics metrics() {
            Map<String, List<ReliabilityBin>> reliability = new LinkedHashMap<>();
            for (int i = 0; i < CLASSES.size(); i++) {
                List<ReliabilityBin> bins = new ArrayList<>();
                for (int j = 0; j < 10; j++) {
                    int n = count[i][j];
                    if (n > 0) bins.add(new ReliabilityBin(j, n, predicted[i][j] / n, (double) actual[i][j] / n));
                }
                reliability.put(CLASSES.get(i), List.copyOf(bins));
            }
            return new Metrics(total, observed, total - observed, cost, observed - cost,
                    cost == 0 ? null : (double) hits / cost, cost == 0 ? null : brier / cost,
                    touched, reversals, breakouts, inconclusive, Collections.unmodifiableMap(reliability));
        }
    }

    private Map<String, Snapshot> snapshots() throws IOException {
        return read(LEDGER, Snapshot.class, Snapshot::forecastId);
    }

    private Map<String, Outcome> outcomes() throws IOException {
        return read("forecast_outcomes.jsonl", Outcome.class, Outcome::forecastId);
    }

    private <T> Map<String, T> read(String name, Class<T> type, Function<T, String> key) throws IOException {
        Path file = directory.resolve(name);
        Map<String, T> rows = new LinkedHashMap<>();
        if (!Files.exists(file)) return rows;
        if (Files.size(file) > MAX_FILE_BYTES) throw new IOException("Forecast ledger file too large");
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (rows.size() >= MAX_RECORDS || line.length() > 4096) throw new IOException("Forecast ledger limit reached");
                T value = JSON.readValue(line, type);
                if (value == null || key.apply(value) == null || rows.putIfAbsent(key.apply(value), value) != null) {
                    throw new IOException("Invalid or duplicate forecast ledger row");
                }
            }
        }
        return rows;
    }

    private void write(String name, Iterable<?> rows) throws IOException {
        Path stage = Files.createTempFile(directory, ".forecast-", ".tmp");
        try {
            var writer = JSON.writer().without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT);
            try (BufferedWriter out = Files.newBufferedWriter(stage, StandardCharsets.UTF_8)) {
                for (Object row : rows) {
                    String line = writer.writeValueAsString(row);
                    if (line.length() > 4096) throw new IOException("Forecast ledger row too large");
                    out.write(line);
                    out.newLine();
                }
            }
            if (Files.size(stage) > MAX_FILE_BYTES) throw new IOException("Forecast ledger file too large");
            // Fail closed on filesystems that cannot publish this replacement atomically.
            Files.move(stage, directory.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    private <T> T withLock(IoOperation<T> operation) throws IOException {
        Files.createDirectories(directory);
        Path canonical = directory.toRealPath();
        synchronized (LOCKS[Math.floorMod(canonical.hashCode(), LOCKS.length)]) {
            try (var channel = FileChannel.open(canonical.resolve(".forecast.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var ignored = channel.lock()) {
                return operation.run();
            }
        }
    }

    @FunctionalInterface
    private interface IoOperation<T> { T run() throws IOException; }

    private static void add(Map<String, Stats> stats, String group, Forecast f, Outcome o) {
        stats.computeIfAbsent(group, ignored -> new Stats()).add(f, o);
    }

    private static Map<String, Metrics> freeze(Map<String, Stats> stats) {
        Map<String, Metrics> result = new LinkedHashMap<>();
        stats.forEach((key, value) -> result.put(key, value.metrics()));
        return Collections.unmodifiableMap(result);
    }

    private static String id(Forecast f, String scopeKey) {
        String identity = scopeKey == null
                ? String.join("|", f.symbol, "ASOF:" + f.createdAtUtcMs, Long.toString(f.evalHorizonMs),
                        f.sourceType, f.session, f.eventType, f.modelSource)
                : String.join("|", f.symbol, f.sourceType, "SCOPE:" + scopeKey);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String label(String value, boolean unknownAllowed) {
        if ((value == null || value.isBlank()) && unknownAllowed) return "UNKNOWN";
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}")) {
            throw new IllegalArgumentException("Invalid forecast dimension");
        }
        return value.toUpperCase(Locale.ROOT);
    }

    private static boolean price(double value) { return Double.isFinite(value) && value > 0; }
    private static boolean optionalPrice(Double value) { return value == null || price(value); }
    private static boolean nonNegative(Double value) { return value == null || Double.isFinite(value) && value >= 0; }
    private static boolean probability(double value) { return Double.isFinite(value) && value >= 0 && value <= 1; }
    private static int binary(String value, String target) { return value.equals(target) ? 1 : 0; }
    private static double sq(double value) { return value * value; }
}
