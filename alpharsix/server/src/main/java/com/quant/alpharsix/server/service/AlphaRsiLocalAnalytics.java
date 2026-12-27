package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.*;

/**
 * Pure deterministic local analytics engine for α-Rsi attribution (Summary, 2D Heatmap,
 * MFE/MAE Exit Diagnostics, Live-vs-Backtest Reconciliation) and Python payload mapping.
 */
final class AlphaRsiLocalAnalytics {

    static final int LOW_SAMPLE_THRESHOLD = 15;
    private static final List<String> SESSION_ORDER =
            List.of("ASIA", "LONDON_OPEN", "LONDON_CORE", "NY_OVERLAP", "NY_LATE", "ROLLOVER");

    private AlphaRsiLocalAnalytics() {}

    static AlphaRsiDtos.AttributionSummary computeSummary(List<AlphaRsiDtos.SnapshotRecord> snaps) {
        List<AlphaRsiDtos.SnapshotRecord> exec = snaps.stream()
                .filter(s -> "EXECUTED".equalsIgnoreCase(s.signalAction()))
                .toList();
        int n = exec.size();
        int filtered = snaps.size() - n;
        double grossWin = 0, grossLoss = 0, sumNet = 0, sumR = 0;
        int winCount = 0, lossCount = 0, rCount = 0;
        double eq = 0, peak = 0, maxDd = 0;
        double slipSum = 0; int slipCnt = 0;
        double liveSlipSum = 0; int liveSlipCnt = 0;
        double btSlipSum = 0; int btSlipCnt = 0;

        for (AlphaRsiDtos.SnapshotRecord s : exec) {
            double p = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
            sumNet += p;
            if (s.rMultiple() != null && Double.isFinite(s.rMultiple())) {
                sumR += s.rMultiple();
                rCount++;
            }
            if (p > 0) { grossWin += p; winCount++; }
            else if (p < 0) { grossLoss += Math.abs(p); lossCount++; }
            eq += p;
            if (eq > peak) peak = eq;
            maxDd = Math.max(maxDd, peak - eq);
            if (s.expectedSlippagePips() != null) {
                slipSum += s.expectedSlippagePips();
                slipCnt++;
                if ("LIVE".equalsIgnoreCase(s.runMode())) { liveSlipSum += s.expectedSlippagePips(); liveSlipCnt++; }
                else if ("BACKTEST".equalsIgnoreCase(s.runMode())) { btSlipSum += s.expectedSlippagePips(); btSlipCnt++; }
            }
        }

        double pf = grossLoss > 1e-9 ? round4(grossWin / grossLoss) : (grossWin > 0 ? 9.99 : 0.0);
        double winRate = n > 0 ? round4((double) winCount / n) : 0.0;
        double avgWin = winCount > 0 ? round2(grossWin / winCount) : 0.0;
        double avgLoss = lossCount > 0 ? round2(grossLoss / lossCount) : 0.0;
        double payoff = avgLoss > 1e-9 ? round4(avgWin / avgLoss) : 0.0;
        Double avgSlip = slipCnt > 0 ? round4(slipSum / slipCnt) : null;
        Double drift = (liveSlipCnt > 0 && btSlipCnt > 0)
                ? round4((liveSlipSum / liveSlipCnt) - (btSlipSum / btSlipCnt))
                : null;

        Map<String, Map<String, Object>> breakdown = new LinkedHashMap<>();
        for (String mode : List.of("LIVE", "DEMO", "BACKTEST")) {
            List<AlphaRsiDtos.SnapshotRecord> modeExec = exec.stream()
                    .filter(s -> mode.equalsIgnoreCase(s.runMode())).toList();
            if (modeExec.isEmpty()) continue;
            double mNet = 0.0, mSumR = 0.0, mWin = 0.0, mLoss = 0.0;
            int mWins = 0, mRCnt = 0;
            for (var ms : modeExec) {
                double mp = ms.netProfitUsd() != null ? ms.netProfitUsd() : 0.0;
                mNet += mp;
                if (mp > 0) { mWin += mp; mWins++; }
                else if (mp < 0) { mLoss += Math.abs(mp); }
                if (ms.rMultiple() != null && Double.isFinite(ms.rMultiple())) {
                    mSumR += ms.rMultiple();
                    mRCnt++;
                }
            }
            Map<String, Object> mStats = new LinkedHashMap<>();
            mStats.put("executedCount", modeExec.size());
            mStats.put("netProfitUsd", round2(mNet));
            mStats.put("winRate", round4((double) mWins / modeExec.size()));
            mStats.put("profitFactor", mLoss > 1e-9 ? round4(mWin / mLoss) : (mWin > 0 ? 9.99 : 0.0));
            mStats.put("expectancyR", mRCnt > 0 ? round4(mSumR / mRCnt) : 0.0);
            breakdown.put(mode, mStats);
        }

        return new AlphaRsiDtos.AttributionSummary(
                snaps.size(), n, filtered, winRate, pf, round2(sumNet),
                n > 0 ? round2(sumNet / n) : 0.0,
                rCount > 0 ? round4(sumR / rCount) : 0.0,
                round2(maxDd), avgWin, avgLoss, payoff, avgSlip, drift, "java", breakdown
        );
    }

    static AlphaRsiDtos.HeatmapResponse computeHeatmap(
            List<AlphaRsiDtos.SnapshotRecord> snaps, String xFactor, String yFactor, int bins, String metric) {
        List<AlphaRsiDtos.SnapshotRecord> exec = snaps.stream()
                .filter(s -> "EXECUTED".equalsIgnoreCase(s.signalAction()))
                .toList();
        boolean useShadow = false;
        List<AlphaRsiDtos.SnapshotRecord> target = exec;
        if (exec.isEmpty() && !snaps.isEmpty()
                && snaps.stream().allMatch(s -> "FILTERED_BY_SLOT".equalsIgnoreCase(s.signalAction()))) {
            target = snaps;
            useShadow = true;
        }
        BucketAssignment xa = assignBuckets(target, xFactor, bins);
        BucketAssignment ya = assignBuckets(target, yFactor, bins);

        Map<String, List<AlphaRsiDtos.SnapshotRecord>> grid = new HashMap<>();
        Map<Integer, List<AlphaRsiDtos.SnapshotRecord>> xGroups = new HashMap<>();
        for (int i = 0; i < target.size(); i++) {
            int xi = xa.indices().get(i);
            int yi = ya.indices().get(i);
            grid.computeIfAbsent(xi + ":" + yi, k -> new ArrayList<>()).add(target.get(i));
            xGroups.computeIfAbsent(xi, k -> new ArrayList<>()).add(target.get(i));
        }

        List<AlphaRsiDtos.HeatmapCell> cells = new ArrayList<>();
        for (int xi = 0; xi < xa.labels().size(); xi++) {
            for (int yi = 0; yi < ya.labels().size(); yi++) {
                List<AlphaRsiDtos.SnapshotRecord> b = grid.getOrDefault(xi + ":" + yi, List.of());
                GroupStat st = calcGroupStat(b, useShadow);
                double mv = switch (metric) {
                    case "expectancy_usd" -> st.expUsd;
                    case "profit_factor" -> st.pf;
                    case "win_rate" -> round2(st.winRate * 100.0);
                    case "count" -> b.size();
                    default -> st.expR;
                };
                cells.add(new AlphaRsiDtos.HeatmapCell(
                        xi, yi, xa.labels().get(xi), ya.labels().get(yi),
                        b.size(), b.size() < LOW_SAMPLE_THRESHOLD, mv,
                        st.expR, st.expUsd, st.pf, st.winRate, st.medianR, st.ciLow, st.ciHigh
                ));
            }
        }

        List<AlphaRsiDtos.BucketStats> xSeries = new ArrayList<>();
        for (int xi = 0; xi < xa.labels().size(); xi++) {
            List<AlphaRsiDtos.SnapshotRecord> b = xGroups.getOrDefault(xi, List.of());
            GroupStat st = calcGroupStat(b, useShadow);
            xSeries.add(new AlphaRsiDtos.BucketStats(
                    xa.labels().get(xi), b.size(), b.size() < LOW_SAMPLE_THRESHOLD,
                    st.expR, st.expUsd, st.pf, st.winRate, st.avgSlip
            ));
        }

        return new AlphaRsiDtos.HeatmapResponse(
                xFactor, yFactor, metric, LOW_SAMPLE_THRESHOLD,
                xa.labels(), ya.labels(), cells, xSeries, "java",
                useShadow ? "SHADOW" : "EXECUTED"
        );
    }

    static AlphaRsiDtos.ExitDiagnosticsResponse computeExitDiagnostics(List<AlphaRsiDtos.SnapshotRecord> snaps) {
        List<AlphaRsiDtos.SnapshotRecord> executed = snaps.stream()
                .filter(s -> "EXECUTED".equals(s.signalAction())).toList();
        List<AlphaRsiDtos.SnapshotRecord> filtered = snaps.stream()
                .filter(s -> "FILTERED_BY_SLOT".equals(s.signalAction())).toList();

        List<Double> allMfe = new ArrayList<>(), allMae = new ArrayList<>();
        List<Double> winMfe = new ArrayList<>(), winMae = new ArrayList<>();
        List<Double> lossMfe = new ArrayList<>(), lossMae = new ArrayList<>();
        List<Double> captureRatios = new ArrayList<>();
        String captureUnit = "UNAVAILABLE";

        for (var s : executed) {
            double pnl = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
            if (s.mfeAtr() != null) {
                allMfe.add(s.mfeAtr());
                if (pnl > 0) winMfe.add(s.mfeAtr());
                else if (pnl < 0) lossMfe.add(s.mfeAtr());
            }
            if (s.maeAtr() != null) {
                allMae.add(s.maeAtr());
                if (pnl > 0) winMae.add(s.maeAtr());
                else if (pnl < 0) lossMae.add(s.maeAtr());
            }
            if (s.rMultiple() != null && Double.isFinite(s.rMultiple())) {
                Map<String, Object> extra = s.extraFeatures() != null ? s.extraFeatures() : Map.of();
                Double slAtr = toFiniteDouble(extra.get("sl_atr"));
                Double mfeR = toFiniteDouble(extra.get("mfe_r"));
                if (slAtr != null && slAtr > 1e-6 && s.mfeAtr() != null && s.mfeAtr() > 1e-6) {
                    double realizedAtr = s.rMultiple() * slAtr;
                    captureRatios.add(Math.max(-1.0, Math.min(1.0, realizedAtr / s.mfeAtr())));
                    captureUnit = "ATR_NORMALIZED";
                } else if (mfeR != null && mfeR > 1e-6) {
                    captureRatios.add(Math.max(-1.0, Math.min(1.0, s.rMultiple() / mfeR)));
                    if ("UNAVAILABLE".equals(captureUnit)) {
                        captureUnit = "R_NORMALIZED";
                    }
                }
            }
        }
        Double avgCapture = captureRatios.isEmpty() ? null
                : round4(captureRatios.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
        AlphaRsiDtos.MfeMaeStats mfeMae = new AlphaRsiDtos.MfeMaeStats(
                summarizePercentiles(allMfe), summarizePercentiles(allMae),
                summarizePercentiles(winMfe), summarizePercentiles(winMae),
                summarizePercentiles(lossMfe), summarizePercentiles(lossMae),
                avgCapture, captureRatios.isEmpty() ? "UNAVAILABLE" : captureUnit
        );

        List<Double> shadowRs = filtered.stream().map(AlphaRsiDtos.SnapshotRecord::shadowRMultiple).filter(v -> v != null).toList();
        List<Double> shadowMfes = filtered.stream().map(AlphaRsiDtos.SnapshotRecord::shadowMfeAtr).filter(v -> v != null).toList();
        List<Double> shadowMaes = filtered.stream().map(AlphaRsiDtos.SnapshotRecord::shadowMaeAtr).filter(v -> v != null).toList();
        int avoidedLosses = (int) shadowRs.stream().filter(r -> r < 0).count();
        int missedWins = (int) shadowRs.stream().filter(r -> r > 0).count();
        double netValueAddR = shadowRs.isEmpty() ? 0.0 : round4(-shadowRs.stream().mapToDouble(Double::doubleValue).sum());
        AlphaRsiDtos.FilterValueAddStats fva = new AlphaRsiDtos.FilterValueAddStats(
                filtered.size(), shadowRs.size(), avoidedLosses, missedWins,
                shadowRs.isEmpty() ? null : round4(shadowRs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                netValueAddR,
                shadowMfes.isEmpty() ? null : round4(shadowMfes.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                shadowMaes.isEmpty() ? null : round4(shadowMaes.stream().mapToDouble(Double::doubleValue).average().orElse(0.0))
        );

        String[][] windowDefs = {
                {"PRE_EVENT_30M", "事件前 [-30m, 0m]"},
                {"POST_EVENT_30M", "事件后 [0m, +30m]"},
                {"COOLDOWN_30_120M", "冷却窗 (+30m, +120m]"},
                {"APPROACH_30_120M", "临近窗 [-120m, -30m)"},
                {"OUTSIDE_120M", "常规时段 (>120m)"},
                {"UNKNOWN", "未关联日历"}
        };
        Map<String, List<AlphaRsiDtos.SnapshotRecord>> byWindow = new LinkedHashMap<>();
        for (String[] def : windowDefs) byWindow.put(def[0], new ArrayList<>());
        for (var s : executed) {
            byWindow.get(classifyEventWindow(s)).add(s);
        }
        List<AlphaRsiDtos.EventWindowStats> windows = new ArrayList<>();
        for (String[] def : windowDefs) {
            List<AlphaRsiDtos.SnapshotRecord> items = byWindow.get(def[0]);
            if (items.isEmpty() && "UNKNOWN".equals(def[0])) continue;
            double grossWin = 0.0, grossLoss = 0.0, sumR = 0.0;
            int wins = 0;
            for (var s : items) {
                double p = s.netProfitUsd() != null ? s.netProfitUsd() : 0.0;
                if (p > 0) { wins++; grossWin += p; }
                else if (p < 0) { grossLoss += Math.abs(p); }
                sumR += s.rMultiple() != null ? s.rMultiple() : 0.0;
            }
            int n = items.size();
            double pf = grossLoss > 1e-9 ? round4(grossWin / grossLoss) : (grossWin > 0 ? 9.99 : 0.0);
            double wr = n > 0 ? round4((double) wins / n) : 0.0;
            double expR = n > 0 ? round4(sumR / n) : 0.0;
            windows.add(new AlphaRsiDtos.EventWindowStats(def[0], def[1], n, n < LOW_SAMPLE_THRESHOLD, expR, pf, wr));
        }

        List<AlphaRsiDtos.MfeMaePoint> scatter = executed.stream()
                .filter(s -> s.mfeAtr() != null && s.maeAtr() != null)
                .limit(300)
                .map(s -> new AlphaRsiDtos.MfeMaePoint(
                        s.signalUid(),
                        round4(s.maeAtr()),
                        round4(s.mfeAtr()),
                        round4(s.rMultiple() != null ? s.rMultiple() : 0.0),
                        round2(s.netProfitUsd() != null ? s.netProfitUsd() : 0.0),
                        (s.netProfitUsd() != null ? s.netProfitUsd() : 0.0) > 0.0
                )).toList();

        return new AlphaRsiDtos.ExitDiagnosticsResponse(
                snaps.size(), executed.size(), filtered.size(), mfeMae, fva, windows, scatter, "java-local"
        );
    }

    static AlphaRsiDtos.ReconcileResponse computeReconcile(
            List<AlphaRsiDtos.SnapshotRecord> liveSnaps,
            List<AlphaRsiDtos.SnapshotRecord> btSnaps,
            int tolSec) {
        long tolMs = tolSec * 1000L;
        List<AlphaRsiDtos.SnapshotRecord> liveSorted = liveSnaps.stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.SnapshotRecord::openTimeUtcMs)).toList();
        List<AlphaRsiDtos.SnapshotRecord> btSorted = btSnaps.stream()
                .sorted(Comparator.comparingLong(AlphaRsiDtos.SnapshotRecord::openTimeUtcMs)).toList();

        boolean[] usedBt = new boolean[btSorted.size()];
        List<AlphaRsiDtos.ReconcilePair> pairs = new ArrayList<>();
        List<String> unmatchedLive = new ArrayList<>();
        int btLeft = 0;

        for (var lv : liveSorted) {
            long lvTs = lv.openTimeUtcMs();
            while (btLeft < btSorted.size() && btSorted.get(btLeft).openTimeUtcMs() < lvTs - tolMs) {
                btLeft++;
            }
            int bestIdx = -1;
            long bestDiff = tolMs + 1;
            for (int i = btLeft; i < btSorted.size() && btSorted.get(i).openTimeUtcMs() <= lvTs + tolMs; i++) {
                if (usedBt[i]) continue;
                var bt = btSorted.get(i);
                if (!lv.symbol().equalsIgnoreCase(bt.symbol()) || !lv.direction().equalsIgnoreCase(bt.direction())) continue;
                long diff = Math.abs(lvTs - bt.openTimeUtcMs());
                if (diff < bestDiff) {
                    bestDiff = diff;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                usedBt[bestIdx] = true;
                var bt = btSorted.get(bestIdx);
                Double slipDelta = (lv.expectedSlippagePips() != null && bt.expectedSlippagePips() != null)
                        ? round4(lv.expectedSlippagePips() - bt.expectedSlippagePips()) : null;
                Double pnlDelta = (lv.netProfitUsd() != null && bt.netProfitUsd() != null)
                        ? round2(lv.netProfitUsd() - bt.netProfitUsd()) : null;
                Double rDelta = (lv.rMultiple() != null && bt.rMultiple() != null)
                        ? round4(lv.rMultiple() - bt.rMultiple()) : null;
                pairs.add(new AlphaRsiDtos.ReconcilePair(
                        lv.symbol(), lv.direction(), lv.signalUid(), bt.signalUid(),
                        lv.openTimeUtcMs(), bt.openTimeUtcMs(), lv.openTimeUtcMs() - bt.openTimeUtcMs(),
                        slipDelta, pnlDelta, rDelta
                ));
            } else {
                unmatchedLive.add(lv.signalUid());
            }
        }
        List<String> unmatchedBt = new ArrayList<>();
        for (int i = 0; i < btSorted.size(); i++) {
            if (!usedBt[i]) unmatchedBt.add(btSorted.get(i).signalUid());
        }
        int denom = Math.max(liveSorted.size(), btSorted.size());
        double alignRate = denom > 0 ? round4((double) pairs.size() / denom) : 0.0;
        List<Double> slips = pairs.stream().map(AlphaRsiDtos.ReconcilePair::slippageDeltaPips)
                .filter(v -> v != null).sorted().toList();
        List<Double> pnls = pairs.stream().map(AlphaRsiDtos.ReconcilePair::pnlDeltaUsd)
                .filter(v -> v != null).toList();
        List<Double> rs = pairs.stream().map(AlphaRsiDtos.ReconcilePair::rDelta)
                .filter(v -> v != null).toList();

        return new AlphaRsiDtos.ReconcileResponse(
                tolSec, liveSorted.size(), btSorted.size(), pairs.size(),
                unmatchedLive.size(), unmatchedBt.size(), alignRate,
                slips.isEmpty() ? null : round4(slips.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                slips.isEmpty() ? null : quantile(slips, 0.50),
                slips.isEmpty() ? null : quantile(slips, 0.95),
                pnls.isEmpty() ? null : round2(pnls.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                rs.isEmpty() ? null : round4(rs.stream().mapToDouble(Double::doubleValue).average().orElse(0.0)),
                pairs.size() > 100 ? pairs.subList(0, 100) : pairs,
                unmatchedLive.size() > 50 ? unmatchedLive.subList(0, 50) : unmatchedLive,
                unmatchedBt.size() > 50 ? unmatchedBt.subList(0, 50) : unmatchedBt,
                "java-local"
        );
    }

    static AlphaRsiDtos.ExitDiagnosticsResponse parsePythonExitDiagnostics(Map<String, Object> m) {
        Map<String, Object> mm = asMap(m.get("mfe_mae"));
        Map<String, Object> fva = asMap(m.get("filter_value_add"));
        List<AlphaRsiDtos.EventWindowStats> windows = asListOfMaps(m.get("event_windows")).stream()
                .map(w -> new AlphaRsiDtos.EventWindowStats(
                        String.valueOf(w.getOrDefault("window_code", "")),
                        String.valueOf(w.getOrDefault("label", "")),
                        intVal(w, "count", 0),
                        Boolean.TRUE.equals(w.get("low_sample")),
                        nullableDouble(w, "expectancy_r") != null ? nullableDouble(w, "expectancy_r") : 0.0,
                        nullableDouble(w, "profit_factor") != null ? nullableDouble(w, "profit_factor") : 0.0,
                        nullableDouble(w, "win_rate") != null ? nullableDouble(w, "win_rate") : 0.0
                )).toList();
        List<AlphaRsiDtos.MfeMaePoint> scatter = asListOfMaps(m.get("scatter_points")).stream()
                .map(p -> new AlphaRsiDtos.MfeMaePoint(
                        String.valueOf(p.getOrDefault("signal_uid", "")),
                        nullableDouble(p, "mae_atr") != null ? nullableDouble(p, "mae_atr") : 0.0,
                        nullableDouble(p, "mfe_atr") != null ? nullableDouble(p, "mfe_atr") : 0.0,
                        nullableDouble(p, "r_multiple") != null ? nullableDouble(p, "r_multiple") : 0.0,
                        nullableDouble(p, "net_profit_usd") != null ? nullableDouble(p, "net_profit_usd") : 0.0,
                        Boolean.TRUE.equals(p.get("is_win"))
                )).toList();
        return new AlphaRsiDtos.ExitDiagnosticsResponse(
                intVal(m, "sample_count", 0),
                intVal(m, "executed_count", 0),
                intVal(m, "filtered_count", 0),
                new AlphaRsiDtos.MfeMaeStats(
                        parsePercentile(asMap(mm.get("all_mfe_atr"))),
                        parsePercentile(asMap(mm.get("all_mae_atr"))),
                        parsePercentile(asMap(mm.get("win_mfe_atr"))),
                        parsePercentile(asMap(mm.get("win_mae_atr"))),
                        parsePercentile(asMap(mm.get("loss_mfe_atr"))),
                        parsePercentile(asMap(mm.get("loss_mae_atr"))),
                        nullableDouble(mm, "avg_mfe_capture_ratio"),
                        strVal(mm, "mfe_capture_unit", "UNAVAILABLE")
                ),
                new AlphaRsiDtos.FilterValueAddStats(
                        intVal(fva, "filtered_count", 0),
                        intVal(fva, "shadow_populated_count", 0),
                        intVal(fva, "avoided_loss_count", 0),
                        intVal(fva, "missed_win_count", 0),
                        nullableDouble(fva, "avg_shadow_r"),
                        nullableDouble(fva, "net_value_add_r") != null ? nullableDouble(fva, "net_value_add_r") : 0.0,
                        nullableDouble(fva, "avg_shadow_mfe_atr"),
                        nullableDouble(fva, "avg_shadow_mae_atr")
                ),
                windows,
                scatter,
                "python-sidecar"
        );
    }

    static AlphaRsiDtos.ReconcileResponse parsePythonReconcile(Map<String, Object> m) {
        List<AlphaRsiDtos.ReconcilePair> pairs = asListOfMaps(m.get("matched_pairs")).stream()
                .map(p -> new AlphaRsiDtos.ReconcilePair(
                        String.valueOf(p.getOrDefault("symbol", "")),
                        String.valueOf(p.getOrDefault("direction", "BUY")),
                        String.valueOf(p.getOrDefault("live_signal_uid", "")),
                        String.valueOf(p.getOrDefault("backtest_signal_uid", "")),
                        longVal(p, "live_open_time_utc_ms", 0L),
                        longVal(p, "backtest_open_time_utc_ms", 0L),
                        longVal(p, "time_delta_ms", 0L),
                        nullableDouble(p, "slippage_delta_pips"),
                        nullableDouble(p, "pnl_delta_usd"),
                        nullableDouble(p, "r_delta")
                )).toList();
        return new AlphaRsiDtos.ReconcileResponse(
                intVal(m, "tolerance_sec", 5),
                intVal(m, "live_count", 0),
                intVal(m, "backtest_count", 0),
                intVal(m, "matched_count", 0),
                intVal(m, "live_only_count", 0),
                intVal(m, "backtest_only_count", 0),
                nullableDouble(m, "signal_alignment_rate") != null ? nullableDouble(m, "signal_alignment_rate") : 0.0,
                nullableDouble(m, "avg_slippage_delta_pips"),
                nullableDouble(m, "p50_slippage_delta_pips"),
                nullableDouble(m, "p95_slippage_delta_pips"),
                nullableDouble(m, "avg_pnl_delta_usd"),
                nullableDouble(m, "avg_r_delta"),
                pairs,
                toStringList(m.get("unmatched_live_uids")),
                toStringList(m.get("unmatched_backtest_uids")),
                "python-sidecar"
        );
    }

    static Map<String, Object> toPythonSnapshotMap(AlphaRsiDtos.SnapshotRecord s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema_version", s.schemaVersion());
        m.put("run_mode", s.runMode());
        m.put("dataset_role", s.datasetRole());
        m.put("source_ref_id", s.sourceRefId());
        m.put("signal_uid", s.signalUid());
        m.put("deal_ticket", s.dealTicket());
        m.put("magic_number", s.magicNumber());
        m.put("symbol", s.symbol());
        m.put("direction", s.direction());
        m.put("signal_action", s.signalAction());
        m.put("open_time_utc_ms", s.openTimeUtcMs());
        m.put("close_time_utc_ms", s.closeTimeUtcMs());
        m.put("session_bucket", s.sessionBucket());
        m.put("hour_utc", s.hourUtc());
        m.put("weekday_utc", s.weekdayUtc());
        m.put("atr_m1_pips", s.atrM1Pips());
        m.put("atr_m5_pips", s.atrM5Pips());
        m.put("atr_pct_rank_60m", s.atrPctRank60m());
        m.put("move_5s_atr_ratio", s.move5sAtrRatio());
        m.put("move_30s_atr_ratio", s.move30sAtrRatio());
        m.put("spread_atr_ratio", s.spreadAtrRatio());
        m.put("spread_pips", s.spreadPips());
        m.put("dist_ema20_atr", s.distEma20Atr());
        m.put("tick_rate_zscore_30s", s.tickRateZscore30s());
        m.put("regime_state", s.regimeState());
        m.put("expected_slippage_pips", s.expectedSlippagePips());
        m.put("net_profit_usd", s.netProfitUsd());
        m.put("r_multiple", s.rMultiple());
        m.put("mfe_atr", s.mfeAtr());
        m.put("mae_atr", s.maeAtr());
        m.put("hold_duration_sec", s.holdDurationSec());
        m.put("mins_to_high_impact_event", s.minsToHighImpactEvent());
        m.put("mins_since_high_impact_event", s.minsSinceHighImpactEvent());
        m.put("shadow_r_multiple", s.shadowRMultiple());
        m.put("shadow_mfe_atr", s.shadowMfeAtr());
        m.put("shadow_mae_atr", s.shadowMaeAtr());
        return m;
    }

    private record BucketAssignment(List<String> labels, List<Integer> indices) {}
    private record GroupStat(double expR, double expUsd, double pf, double winRate, double medianR, double ciLow, double ciHigh, Double avgSlip) {}

    private static BucketAssignment assignBuckets(List<AlphaRsiDtos.SnapshotRecord> snaps, String factor, int bins) {
        if ("session_bucket".equals(factor)) {
            List<String> labels = new ArrayList<>();
            for (String s : SESSION_ORDER) {
                if (snaps.stream().anyMatch(item -> s.equals(item.sessionBucket()))) labels.add(s);
            }
            if (labels.isEmpty()) labels.addAll(SESSION_ORDER);
            Map<String, Integer> idxMap = new HashMap<>();
            for (int i = 0; i < labels.size(); i++) idxMap.put(labels.get(i), i);
            List<Integer> idxs = snaps.stream().map(s -> idxMap.getOrDefault(s.sessionBucket(), 0)).toList();
            return new BucketAssignment(labels, idxs);
        }
        if ("hour_utc".equals(factor)) {
            int step = Math.max(1, 24 / Math.min(bins, 12));
            List<String> labels = new ArrayList<>();
            for (int h = 0; h < 24; h += step) labels.add(String.format("%02d:00", h));
            List<Integer> idxs = snaps.stream().map(s -> Math.min(s.hourUtc() / step, labels.size() - 1)).toList();
            return new BucketAssignment(labels, idxs);
        }
        if ("regime_state".equals(factor)) {
            List<String> labels = snaps.stream().map(s -> s.regimeState() == null ? "UNKNOWN" : s.regimeState())
                    .distinct().sorted().toList();
            if (labels.isEmpty()) labels = List.of("UNKNOWN");
            Map<String, Integer> idxMap = new HashMap<>();
            for (int i = 0; i < labels.size(); i++) idxMap.put(labels.get(i), i);
            List<Integer> idxs = snaps.stream().map(s -> idxMap.getOrDefault(s.regimeState(), 0)).toList();
            return new BucketAssignment(labels, idxs);
        }

        List<Double> vals = snaps.stream().map(s -> extractNumericFactor(s, factor)).toList();
        double lo = Double.POSITIVE_INFINITY, hi = Double.NEGATIVE_INFINITY;
        boolean hasMissing = false;
        for (Double v : vals) {
            if (v != null && Double.isFinite(v)) {
                lo = Math.min(lo, v);
                hi = Math.max(hi, v);
            } else {
                hasMissing = true;
            }
        }
        if (!Double.isFinite(lo)) {
            return new BucketAssignment(List.of("N/A"), snaps.stream().map(s -> 0).toList());
        }
        if (Math.abs(hi - lo) < 1e-9) {
            List<String> singleLabels = new ArrayList<>();
            singleLabels.add(String.format(Locale.US, "%.2f", lo));
            if (hasMissing) singleLabels.add("N/A");
            List<Integer> singleIdxs = new ArrayList<>(vals.size());
            for (Double v : vals) {
                singleIdxs.add((v == null || !Double.isFinite(v)) ? (singleLabels.size() - 1) : 0);
            }
            return new BucketAssignment(singleLabels, singleIdxs);
        }
        double step = (hi - lo) / bins;
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < bins; i++) {
            labels.add(String.format(Locale.US, "[%.2f, %.2f]", lo + i * step, lo + (i + 1) * step));
        }
        int missingIdx = -1;
        if (hasMissing) {
            missingIdx = labels.size();
            labels.add("N/A");
        }
        List<Integer> idxs = new ArrayList<>(vals.size());
        for (Double v : vals) {
            if (v == null || !Double.isFinite(v)) idxs.add(missingIdx);
            else idxs.add(Math.min(bins - 1, Math.max(0, (int) ((v - lo) / step))));
        }
        return new BucketAssignment(labels, idxs);
    }

    private static Double extractNumericFactor(AlphaRsiDtos.SnapshotRecord s, String factor) {
        return switch (factor) {
            case "atr_pct_rank_60m" -> s.atrPctRank60m();
            case "atr_m1_pips" -> s.atrM1Pips();
            case "atr_m5_pips" -> s.atrM5Pips();
            case "move_5s_atr_ratio" -> s.move5sAtrRatio();
            case "move_30s_atr_ratio" -> s.move30sAtrRatio();
            case "spread_atr_ratio" -> s.spreadAtrRatio();
            case "spread_pips" -> s.spreadPips();
            case "dist_ema20_atr" -> s.distEma20Atr();
            case "tick_rate_zscore_30s" -> s.tickRateZscore30s();
            case "weekday_utc" -> (double) s.weekdayUtc();
            case "hold_duration_sec" -> s.holdDurationSec() != null ? s.holdDurationSec().doubleValue() : null;
            case "mins_to_high_impact_event" -> s.minsToHighImpactEvent() != null ? s.minsToHighImpactEvent().doubleValue() : null;
            case "mins_since_high_impact_event" -> s.minsSinceHighImpactEvent() != null ? s.minsSinceHighImpactEvent().doubleValue() : null;
            default -> {
                if (s.extraFeatures() != null) {
                    Object v = s.extraFeatures().get(factor);
                    if (v instanceof Number n && Double.isFinite(n.doubleValue())) {
                        yield n.doubleValue();
                    }
                }
                yield null;
            }
        };
    }

    private static GroupStat calcGroupStat(List<AlphaRsiDtos.SnapshotRecord> items, boolean useShadow) {
        int n = items.size();
        if (n == 0) return new GroupStat(0, 0, 0, 0, 0, 0, 0, null);
        double grossWin = 0, grossLoss = 0, sumP = 0, sumR = 0, slipSum = 0;
        int wins = 0, slipCnt = 0, pCnt = 0;
        List<Double> rs = new ArrayList<>(n);
        for (AlphaRsiDtos.SnapshotRecord s : items) {
            Double rawR = useShadow ? s.shadowRMultiple() : s.rMultiple();
            if (rawR != null && Double.isFinite(rawR)) {
                sumR += rawR;
                rs.add(rawR);
            }
            Double rawP = useShadow ? (rawR != null && Double.isFinite(rawR) ? rawR * 100.0 : null) : s.netProfitUsd();
            if (rawP != null && Double.isFinite(rawP)) {
                sumP += rawP;
                pCnt++;
                if (rawP > 0) { grossWin += rawP; wins++; }
                else if (rawP < 0) { grossLoss += Math.abs(rawP); }
            } else if (!useShadow) {
                pCnt++;
            }
            if (s.expectedSlippagePips() != null) { slipSum += s.expectedSlippagePips(); slipCnt++; }
        }
        int rCnt = rs.size();
        double expR = rCnt > 0 ? round4(sumR / rCnt) : 0.0;
        double expUsd = pCnt > 0 ? round2(sumP / pCnt) : 0.0;
        double pf = grossLoss > 1e-9 ? round4(grossWin / grossLoss) : (grossWin > 0 ? 9.99 : 0.0);
        double wr = pCnt > 0 ? round4((double) wins / pCnt) : 0.0;
        double medianR = 0.0;
        double ciLow = expR, ciHigh = expR;
        if (rCnt > 0) {
            rs.sort(Double::compareTo);
            medianR = round4(rCnt % 2 == 1 ? rs.get(rCnt / 2) : (rs.get(rCnt / 2 - 1) + rs.get(rCnt / 2)) * 0.5);
            if (rCnt > 1) {
                double mean = sumR / rCnt;
                double var = 0;
                for (double r : rs) var += (r - mean) * (r - mean);
                double se = Math.sqrt(var / (rCnt - 1)) / Math.sqrt(rCnt);
                ciLow = round4(mean - 1.96 * se);
                ciHigh = round4(mean + 1.96 * se);
            }
        }
        return new GroupStat(expR, expUsd, pf, wr, medianR, ciLow, ciHigh, slipCnt > 0 ? round4(slipSum / slipCnt) : null);
    }

    private static String classifyEventWindow(AlphaRsiDtos.SnapshotRecord s) {
        Integer to = s.minsToHighImpactEvent();
        Integer since = s.minsSinceHighImpactEvent();
        if (to == null && since == null) return "UNKNOWN";
        if (to != null && to >= 0 && to <= 30) return "PRE_EVENT_30M";
        if (since != null && since >= 0 && since <= 30) return "POST_EVENT_30M";
        if (since != null && since > 30 && since <= 120) return "COOLDOWN_30_120M";
        if (to != null && to > 30 && to <= 120) return "APPROACH_30_120M";
        return "OUTSIDE_120M";
    }

    private static AlphaRsiDtos.PercentileSummary summarizePercentiles(List<Double> values) {
        if (values.isEmpty()) return new AlphaRsiDtos.PercentileSummary(0, 0.0, 0.0, 0.0, 0.0, 0.0);
        List<Double> sorted = values.stream().filter(v -> v != null && Double.isFinite(v)).sorted().toList();
        if (sorted.isEmpty()) return new AlphaRsiDtos.PercentileSummary(0, 0.0, 0.0, 0.0, 0.0, 0.0);
        double mean = round4(sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0));
        return new AlphaRsiDtos.PercentileSummary(
                sorted.size(), mean, quantile(sorted, 0.25), quantile(sorted, 0.50), quantile(sorted, 0.75), quantile(sorted, 0.90)
        );
    }

    private static AlphaRsiDtos.PercentileSummary parsePercentile(Map<String, Object> m) {
        return new AlphaRsiDtos.PercentileSummary(
                intVal(m, "count", 0),
                nullableDouble(m, "mean") != null ? nullableDouble(m, "mean") : 0.0,
                nullableDouble(m, "p25") != null ? nullableDouble(m, "p25") : 0.0,
                nullableDouble(m, "p50") != null ? nullableDouble(m, "p50") : 0.0,
                nullableDouble(m, "p75") != null ? nullableDouble(m, "p75") : 0.0,
                nullableDouble(m, "p90") != null ? nullableDouble(m, "p90") : 0.0
        );
    }
}
