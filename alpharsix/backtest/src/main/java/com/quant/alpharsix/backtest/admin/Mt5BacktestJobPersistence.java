package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Config YAML persistence, job history persistence, and synthetic mock-report fixture generator
 * extracted from {@link Mt5BacktestService}.
 */
final class Mt5BacktestJobPersistence {

    private static final Logger log = LoggerFactory.getLogger(Mt5BacktestJobPersistence.class);
    private static final ObjectMapper JSON = JsonYamlMappers.prettyJson();
    private static final ObjectMapper YAML = JsonYamlMappers.yaml();

    private Mt5BacktestJobPersistence() {}

    record ConfigLoad(Mt5BacktestService.Mt5BacktestConfig config, boolean corrupt) {}

    static Mt5BacktestService.Mt5BacktestConfig loadOrInitConfig(Path configYamlPath) {
        return loadConfig(configYamlPath).config();
    }

    static ConfigLoad loadConfig(Path configYamlPath) {
        try {
            if (configYamlPath != null && Files.exists(configYamlPath)) {
                String raw = Files.readString(configYamlPath, StandardCharsets.UTF_8);
                if (!raw.isBlank()) {
                    Mt5BacktestService.Mt5BacktestConfig c = YAML.readValue(raw, Mt5BacktestService.Mt5BacktestConfig.class);
                    if (c != null) {
                        c.normalize();
                        return new ConfigLoad(c, false);
                    }
                }
                return failClosedConfigLoad(configYamlPath, "config file was empty or parsed as null");
            }
        } catch (Exception ex) {
            return failClosedConfigLoad(configYamlPath, ex.getMessage());
        }
        Mt5BacktestService.Mt5BacktestConfig def = new Mt5BacktestService.Mt5BacktestConfig();
        def.normalize();
        try {
            saveYamlAtomic(configYamlPath, def);
        } catch (Exception ex) {
            log.warn("Failed to persist default MT5 backtest config to {}: {}", configYamlPath, ex.getMessage());
        }
        return new ConfigLoad(def, false);
    }

    private static ConfigLoad failClosedConfigLoad(Path configYamlPath, String reason) {
        Path backup = CorruptFileBackup.backupOnceQuietly(configYamlPath);
        String hint = backup != null ? (" (backup: " + backup.getFileName() + ")") : "";
        log.error("Failed to load {}{}; keeping the original file and refusing agent claims: {}",
                configYamlPath, hint, reason);
        Mt5BacktestService.Mt5BacktestConfig def = new Mt5BacktestService.Mt5BacktestConfig();
        def.normalize();
        return new ConfigLoad(def, true);
    }

    static void saveYamlAtomic(Path path, Object obj) throws IOException {
        if (path == null) return;
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        String yaml = YAML.writeValueAsString(obj);
        Path tmp = path.resolveSibling("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, yaml, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void loadJobsHistory(
            Path jobsHistoryPath,
            Map<String, Mt5BacktestService.BacktestJob> jobs,
            List<String> jobOrder
    ) {
        if (!Files.exists(jobsHistoryPath)) return;
        try {
            List<Mt5BacktestService.BacktestJob> list = JSON.readValue(jobsHistoryPath.toFile(), new TypeReference<>() {});
            if (list != null) {
                for (Mt5BacktestService.BacktestJob j : list) {
                    if (j != null && j.jobId != null) {
                        if ("PARSING".equals(j.status)) {
                            j.status = "RUNNING";
                        }
                        jobs.put(j.jobId, j);
                        jobOrder.add(j.jobId);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to read MT5 backtest jobs history: {}", ex.getMessage());
        }
    }

    static void persistJobsHistory(Path jobsHistoryPath, List<Mt5BacktestService.BacktestJob> jobsList) {
        try {
            Mt5BacktestArchiveStore.writeJsonAtomic(jobsHistoryPath, jobsList);
        } catch (IOException ex) {
            log.warn("Failed to persist MT5 backtest jobs history: {}", ex.getMessage());
        }
    }

    /** Synthetic report JSON for explicit mockRun=true UI demonstration only (never real MT5 evidence). */
    static String buildSyntheticMt5ReportJson(Mt5BacktestService.BacktestJob job) {
        Random rng = new Random(Math.abs((job.jobId + job.symbol + job.timeframe).hashCode()));
        double deposit = job.deposit > 0 ? job.deposit : 10000.0;
        double bal = deposit;
        long startMs = Instant.now().minusSeconds(180L * 86400L).toEpochMilli();
        int totalTrades = 96 + rng.nextInt(48);

        List<Map<String, Object>> trades = new ArrayList<>();
        for (int i = 0; i < totalTrades; i++) {
            long openMs = startMs + (long) i * 36L * 3600_000L + rng.nextInt(12) * 3600_000L;
            boolean buy = rng.nextDouble() < 0.54;
            int utcHour = Instant.ofEpochMilli(openMs).atZone(ZoneOffset.UTC).getHour();
            double winProb = (utcHour >= 7 && utcHour < 20) ? 0.56 : 0.42;
            boolean win = rng.nextDouble() < winProb;
            double pnl = win ? (35.0 + rng.nextDouble() * 140.0) : -(30.0 + rng.nextDouble() * 115.0);
            if (!win && i % 27 == 0) pnl *= 2.4;
            long holdMin = win ? (45 + rng.nextInt(180)) : (90 + rng.nextInt(320));
            long closeMs = openMs + holdMin * 60_000L;
            double comm = -3.5;
            double swap = holdMin > 240 ? -1.8 : 0.0;
            double net = round2(pnl + comm + swap);
            bal = round2(bal + net);
            double basePx = job.symbol.contains("XAU") ? 2620.0 : (job.symbol.contains("JPY") ? 151.5 : 1.085);
            double openPx = round2(basePx + rng.nextGaussian() * (basePx * 0.01));
            double closePx = round2(openPx + (buy ? 1 : -1) * (net / 100.0));

            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("ticket", 100001L + i);
            tr.put("symbol", job.symbol);
            tr.put("side", buy ? "BUY" : "SELL");
            tr.put("volume", 0.10);
            tr.put("openTimeUtcMs", openMs);
            tr.put("closeTimeUtcMs", closeMs);
            tr.put("openPrice", openPx);
            tr.put("closePrice", closePx);
            tr.put("commission", comm);
            tr.put("swap", swap);
            tr.put("profit", round2(pnl));
            tr.put("netProfit", net);
            tr.put("balanceAfter", bal);
            tr.put("comment", win ? "tp" : "sl");
            trades.add(tr);
        }

        List<Mt5BacktestReportParser.SetParamItem> params = job.parameters != null && !job.parameters.isEmpty()
                ? job.parameters
                : List.of(
                        new Mt5BacktestReportParser.SetParamItem("InpLots", "0.10", "0.05", "0.05", "0.30", false),
                        new Mt5BacktestReportParser.SetParamItem("InpStopLossPts", "320", "200", "40", "480", true),
                        new Mt5BacktestReportParser.SetParamItem("InpTakeProfitPts", "520", "320", "50", "800", true),
                        new Mt5BacktestReportParser.SetParamItem("InpMaxSpreadPts", "40", "20", "5", "60", false),
                        new Mt5BacktestReportParser.SetParamItem("InpMagicNumber", "1001", "", "", "", false)
                );

        List<Map<String, Object>> optPasses = new ArrayList<>();
        if (job.optimization > 0) {
            for (int sl = 200; sl <= 440; sl += 60) {
                for (int tp = 350; tp <= 750; tp += 100) {
                    double pfEst = round2(1.05 + rng.nextDouble() * 0.95);
                    double prof = round2((pfEst - 1.0) * 1800.0 - rng.nextDouble() * 200.0);
                    double dd = round2(6.5 + rng.nextDouble() * 14.0);
                    optPasses.add(Map.of(
                            "pass", optPasses.size() + 1,
                            "result", round2(prof / Math.max(1.0, dd)),
                            "profit", prof,
                            "expectedPayoff", round2(prof / totalTrades),
                            "profitFactor", pfEst,
                            "recoveryFactor", round2(prof / Math.max(100.0, deposit * dd / 100.0)),
                            "sharpeRatio", round2(0.4 + rng.nextDouble() * 1.9),
                            "equityDdPct", dd,
                            "trades", totalTrades,
                            "params", Map.of("InpStopLossPts", String.valueOf(sl), "InpTakeProfitPts", String.valueOf(tp))
                    ));
                }
            }
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("eaName", job.eaName);
        root.put("symbol", job.symbol);
        root.put("timeframe", job.timeframe);
        root.put("periodRange", job.fromDate + " ~ " + job.toDate);
        root.put("modelingMode", Mt5BacktestService.modelLabel(job.model) + " [Mock]");
        root.put("currency", job.currency);
        root.put("initialDeposit", deposit);
        root.put("hasForward", job.forwardMode > 0);
        root.put("forwardNetProfit", job.forwardMode > 0 ? round2((bal - deposit) * 0.28) : 0.0);
        root.put("forwardProfitFactor", job.forwardMode > 0 ? 1.32 : 0.0);
        root.put("parameters", params);
        root.put("trades", trades);
        root.put("optimizationPasses", optPasses);
        try {
            return JSON.writeValueAsString(root);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
