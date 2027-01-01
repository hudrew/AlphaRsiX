package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.spi.HotStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.MOCK_ACCOUNT_ID;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.MODE_ON;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.MODE_PAUSE_NEW;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.REDIS_ACCOUNT_PREFIX;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.REDIS_EQUITY_CURVES_KEY;
import static com.quant.alpharsix.backtest.admin.Mt5StrategyControlService.REDIS_POSITIONS_PREFIX;

/**
 * Config YAML, audit JSONL, equity curve JSON, and hot-state mirror persistence extracted from
 * {@link Mt5StrategyControlService} (Architecture Refactoring Plan P2-1).
 *
 * <p>Does NOT make control decisions or own locks; preserves atomic config writes and read-only
 * hot-state mirroring without altering any switch priority or fail-closed semantics.</p>
 */
final class Mt5StrategyControlPersistence {

    private static final Logger log = LoggerFactory.getLogger(Mt5StrategyControlPersistence.class);
    private static final ObjectMapper COMPACT_JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();
    private static final ObjectMapper YAML = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml();
    private static final Duration EQUITY_CURVES_TTL = Duration.ofHours(48);

    private final Path configYamlPath;
    private final Path auditJsonlPath;
    private final Path equityCurvePath;
    private final HotStateStore hotStateStore;
    private final int maxAuditEntries;
    private boolean configCorrupt;

    Mt5StrategyControlPersistence(
            Path configYamlPath,
            Path auditJsonlPath,
            Path equityCurvePath,
            HotStateStore hotStateStore,
            int maxAuditEntries) {
        this.configYamlPath = configYamlPath;
        this.auditJsonlPath = auditJsonlPath;
        this.equityCurvePath = equityCurvePath;
        this.hotStateStore = hotStateStore != null ? hotStateStore : HotStateStore.noop();
        this.maxAuditEntries = maxAuditEntries;
    }

    Mt5StrategyControlService.Mt5StrategiesConfig loadOrInitConfig() {
        configCorrupt = false;
        try {
            if (Files.exists(configYamlPath)) {
                Mt5StrategyControlService.Mt5StrategiesConfig loaded =
                        YAML.readValue(configYamlPath.toFile(), Mt5StrategyControlService.Mt5StrategiesConfig.class);
                if (loaded != null) {
                    normalizeConfig(loaded);
                    return loaded;
                }
                return failClosedAfterCorruptLoad("parsed config was empty");
            }
        } catch (Exception ex) {
            return failClosedAfterCorruptLoad(ex.getMessage());
        }
        Mt5StrategyControlService.Mt5StrategiesConfig def = createDefaultConfig();
        try {
            if (configYamlPath.getParent() != null) {
                Files.createDirectories(configYamlPath.getParent());
            }
            com.quant.alpharsix.ai.util.JsonYamlMappers.writeYamlAtomic(configYamlPath, def);
        } catch (Exception ex) {
            log.warn("Unable to persist default MT5 config: {}", ex.getMessage());
        }
        return def;
    }

    boolean isConfigCorrupt() {
        return configCorrupt;
    }

    void assertConfigWritable() throws IOException {
        if (configCorrupt) {
            throw new IOException("MT5 strategy config is corrupt; repair " + configYamlPath
                    + " before saving so the original file is not overwritten");
        }
    }

    void saveConfig(Mt5StrategyControlService.Mt5StrategiesConfig cfg) throws IOException {
        assertConfigWritable();
        normalizeConfig(cfg);
        com.quant.alpharsix.ai.util.JsonYamlMappers.writeYamlAtomic(configYamlPath, cfg);
    }

    private Mt5StrategyControlService.Mt5StrategiesConfig failClosedAfterCorruptLoad(String reason) {
        configCorrupt = true;
        Path backup = CorruptFileBackup.backupOnceQuietly(configYamlPath);
        String hint = backup != null ? (" (backup: " + backup.getFileName() + ")") : "";
        log.error("Failed to parse {}{}; keeping the original file and forcing close-only: {}",
                configYamlPath, hint, reason);
        return createFailClosedConfig();
    }

    static Mt5StrategyControlService.Mt5StrategiesConfig createFailClosedConfig() {
        Mt5StrategyControlService.Mt5StrategiesConfig cfg = createDefaultConfig();
        cfg.setGlobalMode(MODE_PAUSE_NEW);
        for (Mt5StrategyControlService.StrategyConfig strategy : cfg.getStrategies()) {
            strategy.setDesiredMode(MODE_PAUSE_NEW);
        }
        return cfg;
    }

    void loadAuditHistory(Deque<Mt5StrategyControlService.AuditEntry> target) {
        if (!Files.exists(auditJsonlPath)) return;
        try (var reader = Files.newBufferedReader(auditJsonlPath, StandardCharsets.UTF_8)) {
            ArrayDeque<String> tail = new ArrayDeque<>(maxAuditEntries);
            String raw;
            while ((raw = reader.readLine()) != null) {
                String trimmed = raw.trim();
                if (trimmed.isEmpty()) continue;
                if (tail.size() >= maxAuditEntries) {
                    tail.pollFirst();
                }
                tail.addLast(trimmed);
            }
            for (String line : tail) {
                try {
                    Mt5StrategyControlService.AuditEntry e =
                            COMPACT_JSON.readValue(line, Mt5StrategyControlService.AuditEntry.class);
                    target.addFirst(e);
                } catch (Exception ex) {
                    log.debug("Skipping malformed MT5 audit history line: {}", ex.getMessage());
                }
            }
        } catch (Exception ex) {
            log.debug("Failed to load MT5 audit history: {}", ex.getMessage());
        }
    }

    void appendAuditLine(Mt5StrategyControlService.AuditEntry entry) {
        try {
            if (auditJsonlPath.getParent() != null) {
                Files.createDirectories(auditJsonlPath.getParent());
            }
            String line = COMPACT_JSON.writeValueAsString(entry) + "\n";
            Files.writeString(auditJsonlPath, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ex) {
            log.warn("Failed to append MT5 audit log: {}", ex.getMessage());
        }
    }

    void mirrorAccountHotStateQuietly(
            Mt5StrategyControlService.AccountRuntimeState acc,
            int heartbeatTimeoutSec,
            long configVersion,
            String effectiveGlobalMode,
            Map<String, String> effectiveModeNames) {
        if (!hotStateStore.isAvailable() || acc == null || MOCK_ACCOUNT_ID.equals(acc.accountId)) return;
        try {
            long ttlSec = Math.max(60L, heartbeatTimeoutSec * 3L);
            Duration ttl = Duration.ofSeconds(ttlSec);
            String accKey = REDIS_ACCOUNT_PREFIX + acc.accountId;
            hotStateStore.hset(accKey, "online", String.valueOf(acc.online), ttl);
            hotStateStore.hset(accKey, "server", acc.server != null ? acc.server : "", ttl);
            hotStateStore.hset(accKey, "currency", acc.currency != null ? acc.currency : "USD", ttl);
            hotStateStore.hset(accKey, "balance", String.valueOf(acc.balance), ttl);
            hotStateStore.hset(accKey, "equity", String.valueOf(acc.equity), ttl);
            hotStateStore.hset(accKey, "floatingPnl", String.valueOf(acc.floatingPnl), ttl);
            hotStateStore.hset(accKey, "todayRealizedPnl", String.valueOf(acc.todayRealizedPnl), ttl);
            hotStateStore.hset(accKey, "lastHeartbeatUtcMs", String.valueOf(acc.lastHeartbeatUtcMs), ttl);
            hotStateStore.hset(accKey, "configVersion", String.valueOf(configVersion), ttl);
            hotStateStore.hset(accKey, "effectiveGlobalMode", effectiveGlobalMode != null ? effectiveGlobalMode : MODE_ON, ttl);
            hotStateStore.hset(accKey, "effectiveModes", COMPACT_JSON.writeValueAsString(effectiveModeNames), ttl);
            hotStateStore.hset(accKey, "reportedActualModes", COMPACT_JSON.writeValueAsString(acc.reportedActualModes), ttl);
            hotStateStore.set(REDIS_POSITIONS_PREFIX + acc.accountId, COMPACT_JSON.writeValueAsString(acc.positions), ttl);
        } catch (Exception ex) {
            log.debug("Failed to mirror MT5 account hot state {} to {}: {}", acc.accountId, hotStateStore.backendName(), ex.getMessage());
        }
    }

    void loadEquityCurves(Map<String, List<Mt5StrategyControlService.EquityPoint>> equityCurvesByAccount) {
        Map<String, List<Mt5StrategyControlService.EquityPoint>> loaded = null;
        if (hotStateStore.isAvailable()) {
            try {
                Optional<String> raw = hotStateStore.get(REDIS_EQUITY_CURVES_KEY);
                if (raw.isPresent() && !raw.get().isBlank()) {
                    loaded = COMPACT_JSON.readValue(raw.get(), new TypeReference<>() {});
                }
            } catch (Exception ex) {
                log.debug("Failed to load MT5 equity curves from {}: {}", hotStateStore.backendName(), ex.getMessage());
            }
        }
        if (loaded == null && Files.exists(equityCurvePath)) {
            try {
                loaded = COMPACT_JSON.readValue(equityCurvePath.toFile(), new TypeReference<>() {});
            } catch (Exception ex) {
                log.debug("Failed to load MT5 equity curves from disk: {}", ex.getMessage());
            }
        }
        if (loaded != null) {
            String today = LocalDate.now(ZoneOffset.UTC).toString();
            for (Map.Entry<String, List<Mt5StrategyControlService.EquityPoint>> e : loaded.entrySet()) {
                if (MOCK_ACCOUNT_ID.equals(e.getKey())) continue;
                List<Mt5StrategyControlService.EquityPoint> todayPts = new ArrayList<>();
                for (Mt5StrategyControlService.EquityPoint pt : e.getValue()) {
                    if (today.equals(pt.getUtcDay())) {
                        todayPts.add(pt);
                    }
                }
                if (!todayPts.isEmpty()) {
                    equityCurvesByAccount.put(e.getKey(), todayPts);
                }
            }
        }
    }

    void saveEquityCurvesQuietly(Map<String, List<Mt5StrategyControlService.EquityPoint>> equityCurvesByAccount) {
        try {
            Map<String, List<Mt5StrategyControlService.EquityPoint>> toSave = new LinkedHashMap<>();
            for (Map.Entry<String, List<Mt5StrategyControlService.EquityPoint>> e : equityCurvesByAccount.entrySet()) {
                if (!MOCK_ACCOUNT_ID.equals(e.getKey())) {
                    toSave.put(e.getKey(), new ArrayList<>(e.getValue()));
                }
            }
            if (hotStateStore.isAvailable()) {
                try {
                    hotStateStore.set(REDIS_EQUITY_CURVES_KEY, COMPACT_JSON.writeValueAsString(toSave), EQUITY_CURVES_TTL);
                } catch (Exception ex) {
                    log.debug("Failed to mirror MT5 equity curves to {}: {}", hotStateStore.backendName(), ex.getMessage());
                }
            }
            if (equityCurvePath.getParent() != null) {
                Files.createDirectories(equityCurvePath.getParent());
            }
            Path tmp = equityCurvePath.resolveSibling(equityCurvePath.getFileName() + ".tmp");
            COMPACT_JSON.writeValue(tmp.toFile(), toSave);
            Files.move(tmp, equityCurvePath, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ex) {
            log.warn("Failed to persist MT5 equity curves to {}: {}", equityCurvePath, ex.getMessage());
        }
    }

    static Mt5StrategyControlService.Mt5StrategiesConfig createDefaultConfig() {
        Mt5StrategyControlService.Mt5StrategiesConfig cfg = new Mt5StrategyControlService.Mt5StrategiesConfig();
        List<Mt5StrategyControlService.StrategyConfig> list = new ArrayList<>();

        Mt5StrategyControlService.StrategyConfig s1 = new Mt5StrategyControlService.StrategyConfig();
        s1.setStrategyId("xau-trend-1001");
        s1.setName("黄金趋势突破 EA");
        s1.setMagicNumber(1001L);
        s1.setSymbol("XAUUSD");
        s1.setDesiredMode(MODE_ON);
        s1.setHaltAutoPause(true);
        s1.setAlpharsixTimeframe("H1");
        s1.setAllowedAlpharsixs(new ArrayList<>(List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM")));
        s1.setDailyLossLimitUsd(250.0);
        s1.setNotes("顺势单边突破策略，HALT 黑窗期自动禁止开新仓");
        list.add(s1);

        Mt5StrategyControlService.StrategyConfig s2 = new Mt5StrategyControlService.StrategyConfig();
        s2.setStrategyId("xau-range-1002");
        s2.setName("黄金震荡回归 EA");
        s2.setMagicNumber(1002L);
        s2.setSymbol("XAUUSD");
        s2.setDesiredMode(MODE_PAUSE_NEW);
        s2.setHaltAutoPause(true);
        s2.setAlpharsixTimeframe("M15");
        s2.setAllowedAlpharsixs(new ArrayList<>(List.of("LOW_VOL_RANGE")));
        s2.setDailyLossLimitUsd(150.0);
        s2.setNotes("震荡区间均值回归策略");
        list.add(s2);

        Mt5StrategyControlService.StrategyConfig s3 = new Mt5StrategyControlService.StrategyConfig();
        s3.setStrategyId("usdjpy-swing-2001");
        s3.setName("美日波段策略 EA");
        s3.setMagicNumber(2001L);
        s3.setSymbol("USDJPY");
        s3.setDesiredMode(MODE_ON);
        s3.setHaltAutoPause(true);
        s3.setAlpharsixTimeframe("H1");
        s3.setAllowedAlpharsixs(new ArrayList<>(List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM")));
        s3.setDailyLossLimitUsd(200.0);
        s3.setNotes("主流直盘 H1 波段跟踪策略");
        list.add(s3);

        cfg.setStrategies(list);
        return cfg;
    }

    static void normalizeConfig(Mt5StrategyControlService.Mt5StrategiesConfig cfg) {
        cfg.setGlobalMode(Mt5StrategyControlService.normalizeGlobalMode(cfg.getGlobalMode()));
        if (cfg.getHeartbeatTimeoutSec() < 4) cfg.setHeartbeatTimeoutSec(12);
        if (cfg.getHeartbeatTimeoutSec() > 120) cfg.setHeartbeatTimeoutSec(120);
        if (cfg.getStrategies() == null) cfg.setStrategies(new ArrayList<>());
        for (Mt5StrategyControlService.StrategyConfig st : cfg.getStrategies()) {
            st.setSymbol(Mt5StrategyControlService.normalizeSymbol(st.getSymbol()));
            st.setDesiredMode(Mt5StrategyControlService.normalizeStrategyMode(st.getDesiredMode()));
            st.setAlpharsixTimeframe(Mt5StrategyControlService.normalizeTimeframe(st.getAlpharsixTimeframe()));
            if (st.getAllowedAlpharsixs() == null) {
                st.setAllowedAlpharsixs(new ArrayList<>(List.of("HIGH_VOL_TREND")));
            }
        }
    }

    static Mt5StrategyControlService.Mt5StrategiesConfig deepCopyConfig(Mt5StrategyControlService.Mt5StrategiesConfig src) {
        try {
            return COMPACT_JSON.readValue(
                    COMPACT_JSON.writeValueAsString(src),
                    Mt5StrategyControlService.Mt5StrategiesConfig.class);
        } catch (Exception ex) {
            return src;
        }
    }
}
