package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser.TradeRecord;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/** Pure closed-trade scenario arithmetic on independently admitted USD reports. */
public final class Mt5ArchiveAnalytics {
    private static final long DAY = 86_400_000L;
    private static final int MAX_TRADES = 50_000;
    private static final int MAX_DAYS = 3_660;
    private static final int MAX_CURVE = 1_000;
    private static final int BOOTSTRAPS = 1_000;
    private static final String REVIEW = "HUMAN_REVIEW_ONLY";
    private static final Set<String> SESSIONS = Set.of("ASIA", "LONDON", "NEW_YORK", "ROLLOVER");
    private static final Comparator<TradeRecord> BY_OPEN = Comparator
            .comparingLong(TradeRecord::openTimeUtcMs).thenComparingLong(TradeRecord::ticket);
    private static final Comparator<Close> BY_CLOSE = Comparator
            .comparingLong(Close::timestampMs).thenComparingLong(Close::ticket);

    private Mt5ArchiveAnalytics() {}

    public record WhatIfFilter(List<String> excludeSessions, List<Integer> excludeWeekdays,
                               List<String> excludeRegimes, Double extraSlippageUsdPerLot,
                               Double dailyStopLossUsd) {}
    public record WhatIfResult(String disposition, String currency, RunMetrics baseline,
                               RunMetrics scenario, int excludedTradeCount) {}
    public record RunMetrics(int tradeCount, double netProfitUsd, double maxDrawdownUsd,
                             Double profitFactor, Double winRate, Double expectancyUsd,
                             Double bootstrapDrawdownP95Usd, List<CurvePoint> curve) {}
    public record CurvePoint(long timestampMs, double equityUsd) {}
    /** Declared half-open UTC-millisecond report coverage, not inferred from fills. */
    public record ArchiveTrades(String archiveId, List<TradeRecord> trades, long fromMs, long toMs) {}
    public record PortfolioResult(String disposition, String currency, List<String> archiveIds,
                                  List<List<Double>> correlationMatrix, double netProfitUsd,
                                  double maxDrawdownUsd, Map<String, Double> weights,
                                  Map<String, Double> riskMultipliers, List<CurvePoint> curve,
                                  Map<String, Double> marginalDrawdownUsd, int alignedDays) {}
    private record Close(long timestampMs, long ticket, double pnl) {}
    private record Rules(Set<String> sessions, Set<Integer> weekdays, Set<String> regimes,
                         double slippage, double stop) {
        static Rules of(WhatIfFilter filter) {
            if (filter == null) return new Rules(Set.of(), Set.of(), Set.of(), 0, Double.POSITIVE_INFINITY);
            var sessions = new HashSet<>(nullToEmpty(filter.excludeSessions()));
            if (sessions.remove("NY")) sessions.add("NEW_YORK");
            var weekdays = new HashSet<>(nullToEmpty(filter.excludeWeekdays()));
            var regimes = new HashSet<>(nullToEmpty(filter.excludeRegimes()));
            if (!SESSIONS.containsAll(sessions)
                    || weekdays.stream().anyMatch(v -> v == null || v < 1 || v > 7)
                    || regimes.size() > 50
                    || regimes.stream().anyMatch(v -> v == null || v.isBlank() || v.length() > 64)) {
                throw new IllegalArgumentException("Invalid What-If filter");
            }
            return new Rules(sessions, weekdays, regimes,
                    value(filter.extraSlippageUsdPerLot(), 0, false),
                    value(filter.dailyStopLossUsd(), Double.POSITIVE_INFINITY, true));
        }

        boolean excludes(TradeRecord t, Map<Long, String> regimesByTicket) {
            var utc = Instant.ofEpochMilli(t.openTimeUtcMs()).atOffset(ZoneOffset.UTC);
            return sessions.contains(Mt5BacktestDiagnosticExtractor.classifyUtcSession(utc.getHour()))
                    || weekdays.contains(utc.getDayOfWeek().getValue())
                    || (!regimes.isEmpty() && regimes.contains(regimesByTicket.get(t.ticket())));
        }
    }

    private static <T> List<T> nullToEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static double value(Double input, double fallback, boolean positive) {
        if (input == null) return fallback;
        if (!Double.isFinite(input) || input < 0 || input > 1e9 || (positive && input == 0)) {
            throw new IllegalArgumentException("Invalid USD scenario value");
        }
        return input;
    }

    private static void validateTrades(List<TradeRecord> trades) {
        if (trades == null || trades.size() > MAX_TRADES) throw new IllegalArgumentException("Too many trades");
        for (var t : trades) {
            if (t == null || t.openTimeUtcMs() < 0 || t.closeTimeUtcMs() < t.openTimeUtcMs()
                    || !Double.isFinite(t.netProfit()) || Math.abs(t.netProfit()) > 1e14
                    || !Double.isFinite(t.volume()) || t.volume() <= 0 || t.volume() > 1e6) {
                throw new IllegalArgumentException("Invalid archived trade");
            }
        }
    }

    public static WhatIfResult simulateWhatIf(List<TradeRecord> trades, Map<Long, String> regimeMap,
                                               WhatIfFilter filter) {
        validateTrades(trades);
        var rules = Rules.of(filter);
        var baseline = trades.stream()
                .map(t -> new Close(t.closeTimeUtcMs(), t.ticket(), t.netProfit())).sorted(BY_CLOSE).toList();
        var scenario = filterTrades(trades, regimeMap == null ? Map.of() : regimeMap, rules);
        var span = new TreeMap<Long, Double>();
        for (var c : baseline) span.put(c.timestampMs() / DAY, 0.0);
        return new WhatIfResult(REVIEW, "USD", metrics(baseline, span),
                metrics(scenario, span), trades.size() - scenario.size());
    }

    /** Stop blocks new entries only, from closes known strictly before that entry. */
    private static List<Close> filterTrades(List<TradeRecord> trades, Map<Long, String> regimes, Rules rules) {
        var pending = new PriorityQueue<>(BY_CLOSE);
        var accepted = new ArrayList<Close>();
        long currentDay = -1;
        double realizedToday = 0.0;
        boolean stopped = false;
        for (var t : trades.stream().sorted(BY_OPEN).toList()) {
            long day = t.openTimeUtcMs() / DAY;
            if (currentDay != day) {
                realizedToday = 0;
                stopped = false;
                currentDay = day;
            }
            while (!pending.isEmpty() && pending.peek().timestampMs() < t.openTimeUtcMs()) {
                var close = pending.remove();
                if (close.timestampMs() / DAY == day) {
                    realizedToday += close.pnl();
                    stopped = stopped || realizedToday <= -rules.stop();
                }
            }
            if (stopped || rules.excludes(t, regimes)) continue;
            var close = new Close(t.closeTimeUtcMs(), t.ticket(),
                    t.netProfit() - t.volume() * rules.slippage());
            accepted.add(close);
            pending.add(close);
        }
        accepted.sort(BY_CLOSE);
        return accepted;
    }

    private static RunMetrics metrics(List<Close> rows, Map<Long, Double> days) {
        double equity = 0, peak = 0, dd = 0, grossProfit = 0, grossLoss = 0;
        int wins = 0;
        var daily = new TreeMap<>(days);
        var curve = new ArrayList<CurvePoint>();
        int stride = stride(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            var trade = rows.get(i);
            double net = trade.pnl();
            equity += net;
            peak = Math.max(peak, equity);
            dd = Math.max(dd, peak - equity);
            if (net > 0) {
                grossProfit += net;
                wins++;
            } else {
                grossLoss -= net;
            }
            daily.merge(trade.timestampMs() / DAY, net, Double::sum);
            if (i % stride == 0 || i == rows.size() - 1) {
                curve.add(new CurvePoint(trade.timestampMs(), equity));
            }
        }
        int n = rows.size();
        return new RunMetrics(n, equity, dd, grossLoss > 0 ? grossProfit / grossLoss : null,
                n > 0 ? (double) wins / n : null, n > 0 ? equity / n : null,
                bootstrap(daily), List.copyOf(curve));
    }

    private static int stride(int size) {
        return Math.max(1, (size + MAX_CURVE - 2) / (MAX_CURVE - 1));
    }

    private static Double bootstrap(Map<Long, Double> daily) {
        int n = daily.size();
        if (n < 2 || n > MAX_DAYS) return null;
        double[] source = daily.values().stream().mapToDouble(Double::doubleValue).toArray();
        double[] draws = new double[BOOTSTRAPS];
        var rng = new Random(0xA150L);
        for (int run = 0; run < draws.length; run++) {
            double equity = 0, peak = 0;
            for (int j = 0; j < n; j++) {
                equity += source[rng.nextInt(n)];
                peak = Math.max(peak, equity);
                draws[run] = Math.max(draws[run], peak - equity);
            }
        }
        Arrays.sort(draws);
        return draws[949]; // Nearest-rank 95th percentile for 1,000 samples.
    }

    public static PortfolioResult analyzePortfolio(List<ArchiveTrades> archives) {
        if (archives == null || archives.size() < 2 || archives.size() > 12) {
            throw new IllegalArgumentException("Choose 2–12 archives");
        }
        var ids = new ArrayList<String>();
        long first = 0, last = Long.MAX_VALUE, totalTrades = 0;
        for (var archive : archives) {
            validateArchive(archive, ids);
            first = Math.max(first, archive.fromMs());
            last = Math.min(last, archive.toMs());
            totalTrades += archive.trades().size();
        }
        if (totalTrades > 150_000 || last <= first) {
            throw new IllegalArgumentException("Archives are too large or lack common UTC coverage");
        }
        // Use only fully covered UTC days; incomplete edges cannot be represented as zeros.
        long start = first / DAY + (first % DAY == 0 ? 0 : 1);
        long days = last / DAY - start;
        if (days < 2 || days > MAX_DAYS) {
            throw new IllegalArgumentException("Require 2–3660 common whole UTC days");
        }
        var series = new ArrayList<double[]>();
        for (var archive : archives) series.add(dailySeries(archive.trades(), start, (int) days));
        return summarizePortfolio(ids, series, start, (int) days);
    }

    private static void validateArchive(ArchiveTrades archive, List<String> ids) {
        if (archive == null || archive.archiveId() == null || archive.archiveId().isBlank()
                || ids.contains(archive.archiveId()) || archive.fromMs() < 0
                || archive.toMs() <= archive.fromMs()) {
            throw new IllegalArgumentException("Invalid archive identifier or coverage");
        }
        validateTrades(archive.trades());
        ids.add(archive.archiveId());
    }

    private static double[] dailySeries(List<TradeRecord> trades, long start, int days) {
        double[] daily = new double[days];
        for (var t : trades) {
            long offset = t.closeTimeUtcMs() / DAY - start;
            if (offset >= 0 && offset < days) daily[(int) offset] += t.netProfit();
        }
        return daily;
    }

    private static PortfolioResult summarizePortfolio(List<String> ids, List<double[]> series, long start, int n) {
        double[] aggregate = new double[n];
        double[] sigma = new double[ids.size()];
        var correlation = new ArrayList<List<Double>>();
        for (int i = 0; i < ids.size(); i++) {
            var a = series.get(i);
            sigma[i] = Math.sqrt(centered(a, a) / n);
            var row = new ArrayList<Double>();
            for (double[] b : series) row.add(correlation(a, b));
            correlation.add(java.util.Collections.unmodifiableList(row));
            for (int d = 0; d < n; d++) aggregate[d] += a[d];
        }
        var weights = new LinkedHashMap<String, Double>();
        var risk = new LinkedHashMap<String, Double>();
        weights(ids, sigma, weights, risk);
        double dd = drawdown(aggregate);
        var marginal = new LinkedHashMap<String, Double>();
        for (int i = 0; i < ids.size(); i++) {
            double[] remaining = aggregate.clone();
            for (int d = 0; d < n; d++) remaining[d] -= series.get(i)[d];
            marginal.put(ids.get(i), dd - drawdown(remaining));
        }
        var curve = new ArrayList<CurvePoint>();
        double equity = 0;
        int stride = stride(n);
        for (int i = 0; i < n; i++) {
            equity += aggregate[i];
            if (i % stride == 0 || i == n - 1) curve.add(new CurvePoint((start + i + 1) * DAY - 1, equity));
        }
        return new PortfolioResult(REVIEW, "USD", List.copyOf(ids), List.copyOf(correlation),
                equity, dd, Map.copyOf(weights), Map.copyOf(risk), List.copyOf(curve), Map.copyOf(marginal), n);
    }

    private static void weights(List<String> ids, double[] sigma, Map<String, Double> weights,
                                Map<String, Double> risk) {
        double min = Arrays.stream(sigma).filter(v -> v > 0).min().orElse(0);
        double total = 0;
        if (min == 0) return;
        for (double v : sigma) if (v > 0) total += min / v;
        for (int i = 0; i < sigma.length; i++) {
            double weight = sigma[i] > 0 ? (min / sigma[i]) / total : 0;
            weights.put(ids.get(i), weight);
            risk.put(ids.get(i), Math.min(1.5, weight * ids.size()));
        }
    }

    private static double drawdown(double[] values) {
        double equity = 0, peak = 0, dd = 0;
        for (double value : values) {
            equity += value;
            peak = Math.max(peak, equity);
            dd = Math.max(dd, peak - equity);
        }
        return dd;
    }

    private static Double correlation(double[] a, double[] b) {
        double denominator = Math.sqrt(centered(a, a) * centered(b, b));
        return denominator > 0 ? Math.clamp(centered(a, b) / denominator, -1, 1) : null;
    }

    private static double centered(double[] a, double[] b) {
        double ma = Arrays.stream(a).average().orElseThrow();
        double mb = Arrays.stream(b).average().orElseThrow();
        double total = 0;
        for (int i = 0; i < a.length; i++) total += (a[i] - ma) * (b[i] - mb);
        return total;
    }
}
