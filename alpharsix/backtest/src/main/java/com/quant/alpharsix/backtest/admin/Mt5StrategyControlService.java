package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.common.spi.StrategyRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * MT5 Strategy Switch Control & Live Open-Position PnL Monitoring Service.
 *
 * <p>Architectural Guardrails:
 * <ul>
 *   <li>Completely decoupled from {@code alpharsix-engine} and {@code alpharsix-indicator}; consumes live
 *       multi-timeframe snapshots strictly via SPI 5 ({@link StrategyRouter}).</li>
 *   <li>Control scope is strictly switch permissions (ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX) and
 *       read-only real-time PnL monitoring — never executes remote order placement or forced closes.</li>
 *   <li>Uses Desired vs. Actual two-phase confirmation over MT5 Bridge HTTP heartbeats.</li>
 * </ul>
 */
public final class Mt5StrategyControlService implements StrategyRouter, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Mt5StrategyControlService.class);

    public static final String MODE_ON = "ON";
    public static final String MODE_PAUSE_NEW = "PAUSE_NEW";
    public static final String MODE_OFF = "OFF";
    public static final String MODE_AUTO_ALPHARSIX = "AUTO_ALPHARSIX";

    private static final Set<String> VALID_GLOBAL_MODES = Set.of(MODE_ON, MODE_PAUSE_NEW, MODE_OFF);
    private static final Set<String> VALID_STRATEGY_MODES = Set.of(MODE_ON, MODE_PAUSE_NEW, MODE_OFF, MODE_AUTO_ALPHARSIX);
    static final String MOCK_ACCOUNT_ID = "DEMO_MOCK_88001";
    private static final int MAX_EQUITY_POINTS = 720;
    private static final int MAX_AUDIT_ENTRIES = 250;
    private static final long SSE_PNL_MIN_INTERVAL_MS = 1000L;
    private static final long EQUITY_POINT_MIN_INTERVAL_MS = 5000L;
    public static final String REDIS_ACCOUNT_PREFIX = "mt5:account:";
    public static final String REDIS_POSITIONS_PREFIX = "mt5:positions:";
    public static final String REDIS_EQUITY_CURVES_KEY = "mt5:equity_curves";

    private final AdminEventBus eventBus;
    private final Consumer<String> riskAlertSink;
    private final Mt5StrategyControlPersistence persistence;
    private final Object stateLock = new Object();
    private final AtomicLong configVersion = new AtomicLong(1L);
    private long controlSequence;

    private volatile Mt5StrategiesConfig config;
    private final Map<String, AccountRuntimeState> accounts = new ConcurrentHashMap<>();
    private final Map<String, MultiTimeframeSnapshot> latestSnapshotsBySymbol = new ConcurrentHashMap<>();
    private volatile Map<String, SyncedSnapshot> autoSnapshotsBySymbol = Map.of();

    private record SyncedSnapshot(MultiTimeframeSnapshot snapshot, long lastBarUtcMs) {}
    private final Deque<AuditEntry> auditLog = new ArrayDeque<>();
    private final Map<String, List<EquityPoint>> equityCurvesByAccount = new ConcurrentHashMap<>();
    private final Map<String, Long> lastEquitySampleMs = new ConcurrentHashMap<>();
    private final Map<String, Boolean> dailyLossTriggeredByAccount = new ConcurrentHashMap<>();
    private volatile long lastSsePnlBroadcastMs = 0L;
    private volatile boolean marketDataStale = false;
    private volatile long marketDataAgeSec = -1L;
    private volatile String marketDataStaleReason = "";

    // Mock simulator internal state (used only when mockEnabled == true)
    private final Mt5MockHeartbeatSimulator mockSimulator = new Mt5MockHeartbeatSimulator();

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mt5-control-watchdog");
        t.setDaemon(true);
        return t;
    });

    public Mt5StrategyControlService(
            Path configYamlPath,
            Path outputDir,
            AdminEventBus eventBus,
            Consumer<String> riskAlertSink
    ) {
        this(configYamlPath, outputDir, eventBus, riskAlertSink, HotStateStore.noop());
    }

    public Mt5StrategyControlService(
            Path configYamlPath,
            Path outputDir,
            AdminEventBus eventBus,
            Consumer<String> riskAlertSink,
            HotStateStore hotStateStore
    ) {
        this.eventBus = eventBus;
        this.riskAlertSink = riskAlertSink;
        this.persistence = new Mt5StrategyControlPersistence(
                configYamlPath,
                outputDir.resolve("mt5_audit.jsonl"),
                outputDir.resolve("mt5_equity_curve.json"),
                hotStateStore,
                MAX_AUDIT_ENTRIES
        );
        this.config = this.persistence.loadOrInitConfig();
        this.persistence.loadAuditHistory(this.auditLog);
        this.persistence.loadEquityCurves(this.equityCurvesByAccount);
        if (this.persistence.isConfigCorrupt()) {
            emitAlert("MT5_CONFIG_CORRUPT", "CRITICAL",
                    "MT5 策略配置损坏，已备份原文件且未覆盖；全部策略按只平不开处理，修复配置前拒绝写回",
                    "ALL");
        }
        scheduler.scheduleAtFixedRate(this::runPeriodicTick, 2, 2, TimeUnit.SECONDS);
    }

    public Mt5StrategyControlService(Path configYamlPath, Path outputDir, AdminEventBus eventBus) {
        this(configYamlPath, outputDir, eventBus, null);
    }

    @Override
    public void onMultiTimeframeUpdate(MultiTimeframeSnapshot snapshot, List<AlpharsixEvent> events) {
        if (snapshot == null || snapshot.symbol() == null || snapshot.symbol().isBlank()) {
            return;
        }
        latestSnapshotsBySymbol.put(snapshot.symbol().toUpperCase(Locale.ROOT), snapshot);
    }

    public void updateSnapshots(Map<String, MultiTimeframeSnapshot> snapshots) {
        if (snapshots == null || snapshots.isEmpty()) {
            return;
        }
        for (Map.Entry<String, MultiTimeframeSnapshot> e : snapshots.entrySet()) {
            if (e.getValue() != null) {
                onMultiTimeframeUpdate(e.getValue(), List.of());
            }
        }
    }

    /**
     * Only a successful online sync paired with its evaluated snapshot can grant AUTO.
     * Refreshes from historical files can update the dashboard and HALT view, but not grant AUTO.
     */
    public void updateSyncedSnapshots(List<String> scope, Map<String, MultiTimeframeSnapshot> snapshots,
                                      Map<String, Long> lastBarsUtcMs) {
        synchronized (stateLock) {
            Map<String, SyncedSnapshot> next = new LinkedHashMap<>(autoSnapshotsBySymbol);
            for (String symbol : scope) {
                if (symbol != null && !symbol.isBlank()) next.remove(normalizeSymbol(symbol));
            }
            updateSnapshots(snapshots);
            snapshots.forEach((symbol, snapshot) -> {
                Long barUtcMs = lastBarsUtcMs.get(symbol);
                if (snapshot != null && barUtcMs != null && barUtcMs > 0
                        && symbol.equalsIgnoreCase(snapshot.symbol())) {
                    next.put(normalizeSymbol(symbol), new SyncedSnapshot(snapshot, barUtcMs));
                }
            });
            autoSnapshotsBySymbol = Map.copyOf(next);
        }
    }

    /**
     * Feeds live market-data freshness from {@code KlineDataSourceManager} into the MT5 risk shield.
     * When {@code pauseOnStaleMarketData} is enabled and all live data sources become stale,
     * strategies in {@code AUTO_ALPHARSIX} automatically degrade to {@code PAUSE_NEW} (close-only).
     */
    public void updateMarketDataFreshness(boolean stale, long dataAgeSec, String reason) {
        boolean transitionedToStale = false;
        boolean recoveredFromStale = false;
        String cleanReason = (reason == null || reason.isBlank()) ? "行情数据陈旧" : reason.trim();
        synchronized (stateLock) {
            boolean prev = this.marketDataStale;
            this.marketDataStale = stale;
            this.marketDataAgeSec = dataAgeSec;
            this.marketDataStaleReason = stale ? cleanReason : "";
            if (stale && !prev && config.isPauseOnStaleMarketData()) {
                transitionedToStale = true;
                configVersion.incrementAndGet();
                appendAudit("SYSTEM_RISK", "STALE_MARKET_GUARD", "AUTO_ALPHARSIX",
                        MODE_ON, MODE_PAUSE_NEW, "行情源陈旧保护触发: " + cleanReason);
            } else if (!stale && prev) {
                recoveredFromStale = true;
                configVersion.incrementAndGet();
                appendAudit("SYSTEM_RISK", "STALE_MARKET_RECOVERED", "AUTO_ALPHARSIX",
                        MODE_PAUSE_NEW, MODE_ON, "实时行情源已恢复新鲜，解除陈旧数据保护");
            }
        }
        if (transitionedToStale) {
            emitAlert("STALE_MARKET_DATA", "CRITICAL",
                    "行情源陈旧保护触发 (" + cleanReason + ")，已将 AUTO_ALPHARSIX 策略自动降级为只平不开 (PAUSE_NEW)", "ALL");
            publishImmediatePnlSse("STALE_GUARD");
        } else if (recoveredFromStale) {
            publishImmediatePnlSse("STALE_RECOVERED");
        }
    }

    public String expectedBridgeToken() {
        String env = System.getenv("MT5_BRIDGE_TOKEN");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        Mt5StrategiesConfig cfg = this.config;
        return (cfg != null && cfg.getBridgeToken() != null) ? cfg.getBridgeToken().trim() : "";
    }

    public boolean verifyBridgeToken(String providedToken) {
        String expected = expectedBridgeToken();
        if (expected.isEmpty()) {
            return true;
        }
        return expected.equals(providedToken == null ? "" : providedToken.trim());
    }

    public Mt5StrategiesConfig getConfigSnapshot() {
        synchronized (stateLock) {
            return deepCopyConfig(this.config);
        }
    }

    /**
     * Ingests a heartbeat payload from MT5 Bridge EA and returns the desired effective switch table.
     */
    public int onlineAccountCount() {
        synchronized (stateLock) {
            return (int) accounts.values().stream().filter(account -> account.online).count();
        }
    }

    public Map<String, Object> processHeartbeat(HeartbeatPayload payload) {
        return processHeartbeat(payload, false);
    }

    private Map<String, Object> processHeartbeat(HeartbeatPayload payload, boolean simulated) {
        if (payload == null || ((payload.getAccountId() == null || payload.getAccountId().isBlank())
                && (payload.getLogin() == null || payload.getLogin() <= 0))
                || (payload.getPositions() != null && payload.getPositions().stream().anyMatch(Objects::isNull))
                || (payload.getClosedDealsToday() != null && payload.getClosedDealsToday().stream().anyMatch(Objects::isNull))) {
            throw new IllegalArgumentException("Invalid heartbeat payload");
        }
        long nowMs = System.currentTimeMillis();
        String accountId = resolveAccountId(payload);

        boolean switchJustSynced = false;
        boolean cameOnline = false;
        boolean dailyLossJustTripped = false;
        String dailyLossMessage = "";
        Map<String, Object> response;

        synchronized (stateLock) {
            AccountRuntimeState acc = accounts.computeIfAbsent(accountId, AccountRuntimeState::new);
            boolean wasOnline = heartbeatFresh(acc, nowMs);
            boolean wasConfirmed = acc.controlConfirmed;
            acc.controlConfirmed = wasOnline && nowMs < acc.issuedDeadlineMs && acc.issuedControlId > 0
                    && Objects.equals(payload.getControlAck(), acc.issuedControlId)
                    && Objects.equals(payload.getReportedGlobalMode(), acc.issuedGlobalCode)
                    && acc.issuedModes.equals(payload.getReportedModes());
            if (!acc.controlConfirmed && !simulated) {
                acc.rearmRequired = true;
            }
            acc.login = payload.getLogin() != null ? payload.getLogin() : acc.login;
            acc.server = nonEmptyOr(payload.getServer(), acc.server, "Local-MT5");
            acc.broker = nonEmptyOr(payload.getBroker(), acc.broker, acc.server);
            acc.accountMode = normalizeAccountMode(payload.getAccountMode(), acc.accountMode);
            acc.currency = nonEmptyOr(payload.getCurrency(), acc.currency, "USD");
            acc.balance = payload.getBalance();
            acc.equity = payload.getEquity() > 0 ? payload.getEquity() : (payload.getBalance() + payload.getFloatingPnl());
            acc.margin = payload.getMargin();
            acc.freeMargin = payload.getFreeMargin();
            acc.marginLevel = payload.getMarginLevel();
            acc.tradeAllowed = payload.isTradeAllowed();
            acc.bridgeVersion = nonEmptyOr(payload.getBridgeVersion(), acc.bridgeVersion, "1.0");
            acc.lastHeartbeatUtcMs = nowMs;
            acc.online = true;
            if (!wasOnline) {
                cameOnline = true;
            }

            List<PositionSnapshot> positions = payload.getPositions() != null
                    ? new ArrayList<>(payload.getPositions()) : new ArrayList<>();
            double computedFloat = 0.0;
            for (PositionSnapshot p : positions) {
                p.setSymbol(normalizeSymbol(p.getSymbol()));
                p.setSide(normalizeSide(p.getSide()));
                computedFloat += p.netPnl();
            }
            acc.positions = positions;
            acc.floatingPnl = (positions.isEmpty() && payload.getFloatingPnl() != 0.0)
                    ? payload.getFloatingPnl()
                    : round2(computedFloat);

            List<ClosedDealSnapshot> deals = payload.getClosedDealsToday() != null
                    ? new ArrayList<>(payload.getClosedDealsToday()) : new ArrayList<>();
            for (ClosedDealSnapshot d : deals) {
                d.setSymbol(normalizeSymbol(d.getSymbol()));
                d.setSide(normalizeSide(d.getSide()));
            }
            deals.sort(Comparator.comparingLong(ClosedDealSnapshot::getCloseTimeUtcMs).reversed());
            acc.closedDealsToday = deals;

            if (!deals.isEmpty()) {
                double sumRealized = 0.0;
                int wins = 0;
                int losses = 0;
                for (ClosedDealSnapshot d : deals) {
                    double np = d.netPnl();
                    sumRealized += np;
                    if (np > 0.0001) wins++;
                    else if (np < -0.0001) losses++;
                }
                acc.todayRealizedPnl = round2(sumRealized);
                acc.todayTrades = deals.size();
                acc.todayWinCount = wins;
                acc.todayLossCount = losses;
            } else {
                acc.todayRealizedPnl = round2(payload.getTodayRealizedPnl());
                acc.todayTrades = payload.getTodayTrades();
                acc.todayWinCount = payload.getTodayWinCount();
                acc.todayLossCount = Math.max(0, acc.todayTrades - acc.todayWinCount);
            }

            // Record reported actual modes from MT5 GlobalVariables
            Map<Long, String> prevActual = new HashMap<>(acc.reportedActualModes);
            acc.reportedActualModes.clear();
            acc.reportedGlobalMode = "";
            if (acc.controlConfirmed) {
                for (Map.Entry<String, Integer> e : acc.issuedModes.entrySet()) {
                    acc.reportedActualModes.put(Long.parseLong(e.getKey()), normalizeEffectiveMode(e.getValue()));
                }
                acc.reportedGlobalMode = normalizeEffectiveMode(acc.issuedGlobalCode);
            }

            // Evaluate daily loss limit guard before computing effective modes
            double dailyTotal = round2(acc.todayRealizedPnl + acc.floatingPnl);
            boolean lossExceeded = isAccountDailyLossBreached(acc, dailyTotal);
            boolean prevBreached = dailyLossTriggeredByAccount.getOrDefault(accountId, false);
            if (lossExceeded && !prevBreached && config.isAutoPauseOnDailyLoss()) {
                dailyLossTriggeredByAccount.put(accountId, true);
                dailyLossJustTripped = true;
                dailyLossMessage = String.format(Locale.ROOT,
                        "MT5 账户 %s 触及日亏保护红线（当日净盈亏 %.2f %s），已自动降级为只平不开 (PAUSE_NEW)",
                        accountId, dailyTotal, acc.currency);
                appendAudit("SYSTEM_RISK", "DAILY_LOSS_GUARD", accountId,
                        config.getGlobalMode(), MODE_PAUSE_NEW, dailyLossMessage);
            } else if (!lossExceeded && prevBreached) {
                dailyLossTriggeredByAccount.put(accountId, false);
            }

            // Build effective modes & read-only Protocol v3 risk guidance for every strategy matching this account
            Map<String, Integer> effectiveCodeMap = new LinkedHashMap<>();
            Map<String, String> effectiveNameMap = new LinkedHashMap<>();
            Map<String, Integer> effectiveRiskBpsMap = new LinkedHashMap<>();
            Map<String, Double> effectiveRiskMultMap = new LinkedHashMap<>();
            Map<String, Integer> effectiveDirBiasMap = new LinkedHashMap<>();
            StringBuilder csv = new StringBuilder();
            StringBuilder riskPackCsv = new StringBuilder();

            for (StrategyConfig st : config.getStrategies()) {
                if (!matchesAccount(st, accountId)) continue;
                EffectiveResolution res = resolveEffective(st, acc);
                String magicKey = String.valueOf(st.getMagicNumber());
                int code = modeToCode(res.effectiveMode());
                effectiveCodeMap.merge(magicKey, code, Math::min);

                Mt5ModeResolver.RiskGuidance guidance = resolveRiskGuidance(st, acc, res.effectiveMode());
                effectiveRiskBpsMap.merge(magicKey, guidance.riskBps(), Math::min);
                effectiveDirBiasMap.putIfAbsent(magicKey, guidance.dirBias());

                String nowActual = acc.reportedActualModes.get(st.getMagicNumber());
                String oldActual = prevActual.get(st.getMagicNumber());
                switchJustSynced |= nowActual != null && nowActual.equals(res.effectiveMode())
                        && (!wasConfirmed || !nowActual.equals(oldActual));
            }
            effectiveCodeMap.forEach((magic, code) -> {
                if (!csv.isEmpty()) csv.append(';');
                csv.append(magic).append('=').append(code);
                effectiveNameMap.put(magic, normalizeEffectiveMode(code));
                int riskBps = code == 2 ? effectiveRiskBpsMap.getOrDefault(magic, 100) : 0;
                int dirBias = code == 2 ? effectiveDirBiasMap.getOrDefault(magic, 0) : 0;
                effectiveRiskMultMap.put(magic, riskBps / 100.0);
                effectiveDirBiasMap.put(magic, dirBias);
                if (!riskPackCsv.isEmpty()) riskPackCsv.append(';');
                riskPackCsv.append(magic).append('=').append(code).append(':').append(riskBps).append(':').append(dirBias);
            });

            // Record intraday equity curve point (throttled)
            recordEquityPointIfDue(acc, nowMs);

            String effGlobal = ((acc.rearmRequired || (lossExceeded && config.isAutoPauseOnDailyLoss()))
                    && MODE_ON.equals(config.getGlobalMode()))
                    ? MODE_PAUSE_NEW
                    : config.getGlobalMode();
            acc.issuedGlobalCode = modeToCode(effGlobal);
            acc.issuedModes = Map.copyOf(effectiveCodeMap);
            acc.issuedControlId = ++controlSequence;
            acc.issuedDeadlineMs = nowMs + config.getHeartbeatTimeoutSec() * 1000L;
            mirrorAccountHotStateQuietly(acc, effGlobal, effectiveNameMap);

            response = new LinkedHashMap<>();
            response.put("ok", true);
            response.put("accountId", accountId);
            response.put("configVersion", configVersion.get());
            response.put("serverUtcMs", nowMs);
            response.put("globalMode", effGlobal);
            response.put("globalModeCode", modeToCode(effGlobal));
            response.put("effectiveModes", effectiveCodeMap);
            response.put("effectiveModeNames", effectiveNameMap);
            response.put("effectiveModesCsv", csv.toString());
            response.put("effectiveRiskMultipliers", effectiveRiskMultMap);
            response.put("effectiveDirectionBiases", effectiveDirBiasMap);
            response.put("effectiveRiskPackCsv", riskPackCsv.toString());
            response.put("controlId", acc.issuedControlId);
            response.put("controlTtlSec", config.getHeartbeatTimeoutSec());
        }

        if (cameOnline) {
            appendAudit("MT5_BRIDGE", "TERMINAL_ONLINE", accountId, "OFFLINE", "ONLINE",
                    "MT5 Bridge 心跳已恢复连接");
        }
        if (dailyLossJustTripped) {
            emitAlert("DAILY_LOSS_GUARD", "HIGH", dailyLossMessage, accountId);
        }
        if (switchJustSynced && eventBus != null) {
            eventBus.publish("MT5_SWITCH_SYNCED", Map.of(
                    "accountId", accountId,
                    "configVersion", configVersion.get(),
                    "utcMs", nowMs
            ));
        }
        maybePublishPnlSse(accountId, nowMs, cameOnline || switchJustSynced);
        return response;
    }

    /**
     * Full overview snapshot for the Vue 3 MT5 Strategy & Live PnL Console.
     */
    public Map<String, Object> getOverview(String requestedAccountId) {
        long nowMs = System.currentTimeMillis();
        synchronized (stateLock) {
            refreshOnlineFlagsLocked(nowMs);
            return Mt5StrategyOverviewBuilder.buildOverviewLocked(
                    nowMs,
                    requestedAccountId,
                    config,
                    configVersion.get(),
                    !expectedBridgeToken().isEmpty(),
                    marketDataStale,
                    marketDataAgeSec,
                    marketDataStaleReason,
                    accounts,
                    dailyLossTriggeredByAccount,
                    latestSnapshotsBySymbol,
                    equityCurvesByAccount,
                    auditLog,
                    this::resolveEffective
            );
        }
    }

    public Map<String, Object> updateGlobalSettings(Map<String, Object> patch) throws IOException {
        synchronized (stateLock) {
            persistence.assertConfigWritable();
            String prevGlobal = config.getGlobalMode();
            if (patch.containsKey("globalMode")) {
                String nm = normalizeGlobalMode(patch.get("globalMode"));
                config.setGlobalMode(nm);
            }
            if (patch.containsKey("heartbeatTimeoutSec") && patch.get("heartbeatTimeoutSec") instanceof Number n) {
                config.setHeartbeatTimeoutSec(Math.max(4, Math.min(120, n.intValue())));
            }
            if (patch.containsKey("maxDailyLossUsd") && patch.get("maxDailyLossUsd") instanceof Number n) {
                config.setMaxDailyLossUsd(Math.max(0.0, n.doubleValue()));
            }
            if (patch.containsKey("maxDailyLossPct") && patch.get("maxDailyLossPct") instanceof Number n) {
                config.setMaxDailyLossPct(Math.max(0.0, Math.min(100.0, n.doubleValue())));
            }
            if (patch.containsKey("autoPauseOnDailyLoss") && patch.get("autoPauseOnDailyLoss") instanceof Boolean b) {
                config.setAutoPauseOnDailyLoss(b);
            }
            if (patch.containsKey("pauseOnStaleMarketData") && patch.get("pauseOnStaleMarketData") instanceof Boolean b) {
                config.setPauseOnStaleMarketData(b);
            }
            if (patch.containsKey("staleMarketDataSec") && patch.get("staleMarketDataSec") instanceof Number n) {
                config.setStaleMarketDataSec(Math.max(60, Math.min(86400, n.intValue())));
            }
            if (patch.containsKey("bridgeToken") && patch.get("bridgeToken") instanceof String s) {
                config.setBridgeToken(s.trim());
            }
            configVersion.incrementAndGet();
            saveConfigLocked();
            if (MODE_ON.equals(patch.get("globalMode"))) {
                long nowMs = System.currentTimeMillis();
                for (AccountRuntimeState acc : accounts.values()) {
                    if (acc.controlConfirmed && nowMs < acc.issuedDeadlineMs && heartbeatFresh(acc, nowMs)) {
                        acc.rearmRequired = false;
                    }
                }
            }

            String reason = String.valueOf(patch.getOrDefault("reason", "控制台修改全局开关/风控设置"));
            appendAudit("ADMIN_UI", "GLOBAL_SETTINGS", "ALL", prevGlobal, config.getGlobalMode(), reason);
        }
        publishImmediatePnlSse("ALL");
        return getOverview(null);
    }

    public Map<String, Object> updateStrategyMode(String strategyId, String desiredMode, String reason) throws IOException {
        String normalized = normalizeStrategyMode(desiredMode);
        synchronized (stateLock) {
            persistence.assertConfigWritable();
            StrategyConfig target = findStrategyLocked(strategyId);
            if (target == null) {
                throw new IllegalArgumentException("未找到策略: " + strategyId);
            }
            String before = target.getDesiredMode();
            target.setDesiredMode(normalized);
            configVersion.incrementAndGet();
            saveConfigLocked();
            appendAudit("ADMIN_UI", "STRATEGY_SWITCH",
                    target.getName() + " (Magic " + target.getMagicNumber() + ")",
                    before, normalized,
                    (reason == null || reason.isBlank()) ? "网页控制台切换策略开关" : reason.trim());
        }
        publishImmediatePnlSse(strategyId);
        return getOverview(null);
    }

    public Map<String, Object> upsertStrategy(String strategyIdOrNull, StrategyConfig incoming) throws IOException {
        if (incoming == null) {
            throw new IllegalArgumentException("Strategy payload is required");
        }
        if (incoming.getName() == null || incoming.getName().isBlank()) {
            throw new IllegalArgumentException("策略名称不能为空");
        }
        if (incoming.getMagicNumber() <= 0) {
            throw new IllegalArgumentException("MagicNumber 必须为正整数");
        }
        incoming.setSymbol(normalizeSymbol(incoming.getSymbol()));
        if (incoming.getSymbol().isBlank()) {
            throw new IllegalArgumentException("品种代码不能为空");
        }
        incoming.setDesiredMode(normalizeStrategyMode(incoming.getDesiredMode()));
        incoming.setAlpharsixTimeframe(normalizeTimeframe(incoming.getAlpharsixTimeframe()));
        if (incoming.getAllowedAlpharsixs() == null || incoming.getAllowedAlpharsixs().isEmpty()) {
            incoming.setAllowedAlpharsixs(new ArrayList<>(List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM")));
        }

        synchronized (stateLock) {
            persistence.assertConfigWritable();
            StrategyConfig existing = (strategyIdOrNull != null && !strategyIdOrNull.isBlank())
                    ? findStrategyLocked(strategyIdOrNull) : null;

            for (StrategyConfig st : config.getStrategies()) {
                if (existing != null && st.getStrategyId().equals(existing.getStrategyId())) continue;
                if (st.getMagicNumber() == incoming.getMagicNumber()
                        && st.getAccountId().equalsIgnoreCase(incoming.getAccountId())) {
                    throw new IllegalArgumentException("MagicNumber " + incoming.getMagicNumber() + " 已存在重复绑定");
                }
            }

            if (existing == null) {
                String newId = (incoming.getStrategyId() != null && !incoming.getStrategyId().isBlank())
                        ? sanitizeId(incoming.getStrategyId())
                        : (incoming.getSymbol().toLowerCase(Locale.ROOT) + "-" + incoming.getMagicNumber()
                           + "-" + UUID.randomUUID().toString().substring(0, 4));
                incoming.setStrategyId(newId);
                config.getStrategies().add(incoming);
                appendAudit("ADMIN_UI", "STRATEGY_CREATE",
                        incoming.getName() + " (Magic " + incoming.getMagicNumber() + ")",
                        "-", incoming.getDesiredMode(), "新增 MT5 策略映射");
            } else {
                String before = existing.getDesiredMode();
                existing.setName(incoming.getName());
                existing.setMagicNumber(incoming.getMagicNumber());
                existing.setSymbol(incoming.getSymbol());
                existing.setAccountId(incoming.getAccountId());
                existing.setDesiredMode(incoming.getDesiredMode());
                existing.setHaltAutoPause(incoming.isHaltAutoPause());
                existing.setAlpharsixTimeframe(incoming.getAlpharsixTimeframe());
                existing.setAllowedAlpharsixs(new ArrayList<>(incoming.getAllowedAlpharsixs()));
                existing.setDailyLossLimitUsd(incoming.getDailyLossLimitUsd());
                existing.setNotes(incoming.getNotes());
                appendAudit("ADMIN_UI", "STRATEGY_UPDATE",
                        existing.getName() + " (Magic " + existing.getMagicNumber() + ")",
                        before, existing.getDesiredMode(), "更新 MT5 策略配置");
            }

            configVersion.incrementAndGet();
            saveConfigLocked();
        }
        publishImmediatePnlSse("CONFIG");
        return getOverview(null);
    }

    public Map<String, Object> deleteStrategy(String strategyId) throws IOException {
        synchronized (stateLock) {
            persistence.assertConfigWritable();
            StrategyConfig target = findStrategyLocked(strategyId);
            if (target == null) {
                throw new IllegalArgumentException("未找到策略: " + strategyId);
            }
            config.getStrategies().remove(target);
            configVersion.incrementAndGet();
            saveConfigLocked();
            appendAudit("ADMIN_UI", "STRATEGY_DELETE",
                    target.getName() + " (Magic " + target.getMagicNumber() + ")",
                    target.getDesiredMode(), "DELETED", "移除策略映射");
        }
        publishImmediatePnlSse("CONFIG");
        return getOverview(null);
    }

    public Map<String, Object> setMockEnabled(boolean enabled) throws IOException {
        synchronized (stateLock) {
            persistence.assertConfigWritable();
            boolean prev = config.isMockEnabled();
            config.setMockEnabled(enabled);
            saveConfigLocked();
            if (!enabled) {
                accounts.remove(MOCK_ACCOUNT_ID);
                equityCurvesByAccount.remove(MOCK_ACCOUNT_ID);
                mockSimulator.clearModes();
            }
            if (prev != enabled) {
                appendAudit("ADMIN_UI", "MOCK_SIMULATOR", MOCK_ACCOUNT_ID,
                        String.valueOf(prev), String.valueOf(enabled),
                        enabled ? "开启本地模拟 MT5 推流器" : "关闭本地模拟 MT5 推流器");
            }
        }
        if (enabled) {
            runMockHeartbeatTick();
        } else {
            publishImmediatePnlSse(MOCK_ACCOUNT_ID);
        }
        return getOverview(null);
    }

    public List<AuditEntry> getAuditLog() {
        synchronized (stateLock) {
            return new ArrayList<>(auditLog);
        }
    }

    public Map<String, Object> getMql5IntegrationSnippet() {
        synchronized (stateLock) {
            return Mt5StrategyOverviewBuilder.buildMql5IntegrationSnippet(config.getStrategies());
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }

    // ==================== Periodic Watchdog & Optional Mock Simulator ====================

    private void runPeriodicTick() {
        try {
            if (config != null && config.isMockEnabled()) {
                runMockHeartbeatTick();
            }
            checkOfflineWatchdog();
        } catch (Exception ex) {
            log.debug("MT5 control periodic tick error: {}", ex.getMessage());
        }
    }

    private void checkOfflineWatchdog() {
        long nowMs = System.currentTimeMillis();
        List<String> newlyOffline = new ArrayList<>();
        synchronized (stateLock) {
            for (AccountRuntimeState acc : accounts.values()) {
                if (acc.online && !heartbeatFresh(acc, nowMs)) {
                    acc.online = false;
                    newlyOffline.add(acc.accountId);
                    appendAudit("WATCHDOG", "TERMINAL_OFFLINE", acc.accountId, "ONLINE", "OFFLINE",
                            "超过 " + config.getHeartbeatTimeoutSec() + " 秒未收到 MT5 Bridge 心跳");
                }
            }
        }
        for (String accId : newlyOffline) {
            emitAlert("TERMINAL_OFFLINE", "HIGH",
                    "MT5 终端 " + accId + " 心跳超时已失联，开关状态暂无法同步确认", accId);
        }
    }

    private void runMockHeartbeatTick() {
        AccountRuntimeState mock = accounts.get(MOCK_ACCOUNT_ID);
        HeartbeatPayload hb = mockSimulator.nextHeartbeat(
                MOCK_ACCOUNT_ID,
                mock != null ? mock.issuedControlId : null,
                mock != null ? mock.issuedGlobalCode : null
        );
        Map<String, Object> resp = processHeartbeat(hb, true);
        mockSimulator.recordEffectiveResponse(resp);
    }

    // ==================== Effective Mode & Risk Helpers ====================

    record EffectiveResolution(String effectiveMode, String reason) {}

    private EffectiveResolution resolveEffective(StrategyConfig st, AccountRuntimeState acc) {
        Mt5ModeResolver.AccountGuardContext accCtx = acc == null ? null : new Mt5ModeResolver.AccountGuardContext(
                acc.balance,
                acc.todayRealizedPnl,
                acc.floatingPnl,
                acc.rearmRequired,
                computeStrategyDailyPnl(acc, st.getMagicNumber())
        );
        SyncedSnapshot synced = autoSnapshotsBySymbol.get(st.getSymbol());
        long nowMs = System.currentTimeMillis();
        MultiTimeframeSnapshot freshAuto = synced != null && synced.lastBarUtcMs() <= nowMs
                && nowMs - synced.lastBarUtcMs() < 1000L * config.getStaleMarketDataSec() ? synced.snapshot() : null;
        Mt5ModeResolver.Resolution res = Mt5ModeResolver.resolve(
                st, config, latestSnapshotsBySymbol, freshAuto, marketDataStale, marketDataStaleReason, accCtx);
        return new EffectiveResolution(res.effectiveMode(), res.reason());
    }

    private Mt5ModeResolver.RiskGuidance resolveRiskGuidance(StrategyConfig st, AccountRuntimeState acc, String effectiveMode) {
        Mt5ModeResolver.AccountGuardContext accCtx = acc == null ? null : new Mt5ModeResolver.AccountGuardContext(
                acc.balance,
                acc.todayRealizedPnl,
                acc.floatingPnl,
                acc.rearmRequired,
                computeStrategyDailyPnl(acc, st.getMagicNumber())
        );
        return Mt5ModeResolver.resolveRiskGuidance(st, config, effectiveMode, latestSnapshotsBySymbol, accCtx);
    }

    private boolean isAccountDailyLossBreached(AccountRuntimeState acc, double dailyTotalPnl) {
        return Mt5ModeResolver.isAccountDailyLossBreached(config, acc.balance, dailyTotalPnl);
    }

    private double computeStrategyDailyPnl(AccountRuntimeState acc, long magic) {
        double sum = 0.0;
        for (PositionSnapshot p : acc.positions) {
            if (p.getMagicNumber() == magic) sum += p.netPnl();
        }
        for (ClosedDealSnapshot d : acc.closedDealsToday) {
            if (d.getMagicNumber() == magic) sum += d.netPnl();
        }
        return sum;
    }

    private void refreshOnlineFlagsLocked(long nowMs) {
        for (AccountRuntimeState acc : accounts.values()) {
            acc.online = heartbeatFresh(acc, nowMs);
        }
    }

    private boolean heartbeatFresh(AccountRuntimeState acc, long nowMs) {
        long ageMs = nowMs - acc.lastHeartbeatUtcMs;
        return acc.lastHeartbeatUtcMs > 0 && ageMs >= 0 && ageMs < config.getHeartbeatTimeoutSec() * 1000L;
    }

    private void recordEquityPointIfDue(AccountRuntimeState acc, long nowMs) {
        long prevMs = lastEquitySampleMs.getOrDefault(acc.accountId, 0L);
        if (nowMs - prevMs < EQUITY_POINT_MIN_INTERVAL_MS) {
            return;
        }
        lastEquitySampleMs.put(acc.accountId, nowMs);
        List<EquityPoint> pts = equityCurvesByAccount.computeIfAbsent(acc.accountId, k -> new ArrayList<>());
        String todayUtc = LocalDate.now(ZoneOffset.UTC).toString();
        if (!pts.isEmpty() && !todayUtc.equals(pts.get(pts.size() - 1).getUtcDay())) {
            pts.clear();
        }
        EquityPoint pt = new EquityPoint();
        pt.setUtcMs(nowMs);
        pt.setUtcDay(todayUtc);
        pt.setBalance(round2(acc.balance));
        pt.setEquity(round2(acc.equity));
        pt.setFloatingPnl(round2(acc.floatingPnl));
        pt.setTodayRealizedPnl(round2(acc.todayRealizedPnl));
        pt.setTotalDailyPnl(round2(acc.todayRealizedPnl + acc.floatingPnl));
        pt.setOpenCount(acc.positions.size());
        pts.add(pt);
        if (pts.size() > MAX_EQUITY_POINTS) {
            pts.remove(0);
        }
        saveEquityCurvesQuietly();
    }

    private void maybePublishPnlSse(String accountId, long nowMs, boolean force) {
        if (eventBus == null) return;
        if (!force && (nowMs - lastSsePnlBroadcastMs) < SSE_PNL_MIN_INTERVAL_MS) {
            return;
        }
        lastSsePnlBroadcastMs = nowMs;
        eventBus.publish("MT5_PNL_UPDATE", Map.of(
                "accountId", accountId,
                "configVersion", configVersion.get(),
                "utcMs", nowMs
        ));
    }

    private void publishImmediatePnlSse(String scope) {
        if (eventBus == null) return;
        lastSsePnlBroadcastMs = System.currentTimeMillis();
        eventBus.publish("MT5_PNL_UPDATE", Map.of(
                "scope", scope,
                "configVersion", configVersion.get(),
                "utcMs", lastSsePnlBroadcastMs
        ));
    }

    private void emitAlert(String kind, String severity, String message, String accountId) {
        if (eventBus != null) {
            eventBus.publish("MT5_ALERT", Map.of(
                    "kind", kind,
                    "severity", severity,
                    "accountId", accountId,
                    "message", message,
                    "utcMs", System.currentTimeMillis()
            ));
        }
        if (riskAlertSink != null) {
            try {
                riskAlertSink.accept(message);
            } catch (Exception ex) {
                log.debug("MT5 risk alert webhook sink error: {}", ex.getMessage());
            }
        }
    }

    private void appendAudit(String actor, String action, String target, String beforeVal, String afterVal, String reason) {
        AuditEntry entry = new AuditEntry();
        entry.setId(UUID.randomUUID().toString().substring(0, 8));
        entry.setUtcMs(System.currentTimeMillis());
        entry.setActor(actor);
        entry.setAction(action);
        entry.setTarget(target);
        entry.setBeforeState(beforeVal);
        entry.setAfterState(afterVal);
        entry.setReason(reason);

        synchronized (stateLock) {
            auditLog.addFirst(entry);
            while (auditLog.size() > MAX_AUDIT_ENTRIES) {
                auditLog.removeLast();
            }
        }
        persistence.appendAuditLine(entry);
    }

    // ==================== Persistence Helpers ====================

    private void saveConfigLocked() throws IOException {
        persistence.assertConfigWritable();
        persistence.saveConfig(this.config);
    }

    private void mirrorAccountHotStateQuietly(
            AccountRuntimeState acc,
            String effectiveGlobalMode,
            Map<String, String> effectiveModeNames) {
        persistence.mirrorAccountHotStateQuietly(
                acc, config.getHeartbeatTimeoutSec(), configVersion.get(), effectiveGlobalMode, effectiveModeNames);
    }

    private void saveEquityCurvesQuietly() {
        persistence.saveEquityCurvesQuietly(equityCurvesByAccount);
    }

    private StrategyConfig findStrategyLocked(String strategyId) {
        if (strategyId == null) return null;
        for (StrategyConfig st : config.getStrategies()) {
            if (strategyId.equals(st.getStrategyId())) {
                return st;
            }
        }
        return null;
    }

    static boolean matchesAccount(StrategyConfig st, String accountId) {
        return st.getAccountId() == null || st.getAccountId().isBlank()
                || st.getAccountId().equalsIgnoreCase(accountId);
    }

    private static Mt5StrategiesConfig deepCopyConfig(Mt5StrategiesConfig src) {
        return Mt5StrategyControlPersistence.deepCopyConfig(src);
    }

    private static String resolveAccountId(HeartbeatPayload p) {
        if (p.getAccountId() != null && !p.getAccountId().isBlank()) {
            return p.getAccountId().trim();
        }
        String mode = normalizeAccountMode(p.getAccountMode(), "DEMO");
        long login = p.getLogin() != null ? p.getLogin() : 0L;
        return mode + "_" + login;
    }

    public static int modeToCode(String mode) {
        if (MODE_ON.equalsIgnoreCase(mode)) return 2;
        if (MODE_PAUSE_NEW.equalsIgnoreCase(mode)) return 1;
        return 0;
    }

    public static String normalizeEffectiveMode(Object raw) {
        if (raw == null) return MODE_OFF;
        if (raw instanceof Number n) {
            int code = n.intValue();
            if (code >= 2) return MODE_ON;
            if (code == 1) return MODE_PAUSE_NEW;
            return MODE_OFF;
        }
        String s = String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if ("2".equals(s) || MODE_ON.equals(s)) return MODE_ON;
        if ("1".equals(s) || MODE_PAUSE_NEW.equals(s)) return MODE_PAUSE_NEW;
        return MODE_OFF;
    }

    static String normalizeGlobalMode(Object raw) {
        String s = raw == null ? MODE_ON : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (!VALID_GLOBAL_MODES.contains(s)) {
            throw new IllegalArgumentException("无效全局模式: " + raw + "（允许 ON / PAUSE_NEW / OFF）");
        }
        return s;
    }

    static String normalizeStrategyMode(Object raw) {
        String s = raw == null ? MODE_ON : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (!VALID_STRATEGY_MODES.contains(s)) {
            throw new IllegalArgumentException("无效策略模式: " + raw + "（允许 ON / PAUSE_NEW / OFF / AUTO_ALPHARSIX）");
        }
        return s;
    }

    private static String normalizeAccountMode(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback != null ? fallback : "DEMO";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        return ("LIVE".equals(u) || "REAL".equals(u)) ? "LIVE" : "DEMO";
    }

    static String normalizeSymbol(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String normalizeSide(String raw) {
        if (raw == null) return "BUY";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        return ("SELL".equals(u) || "SHORT".equals(u) || "1".equals(u)) ? "SELL" : "BUY";
    }

    static String normalizeTimeframe(String raw) {
        if (raw == null || raw.isBlank()) return "H1";
        try {
            return Timeframe.valueOf(raw.trim().toUpperCase(Locale.ROOT)).name();
        } catch (Exception ex) {
            return "H1";
        }
    }

    private static Timeframe parseTimeframe(String raw) {
        try {
            return Timeframe.valueOf(normalizeTimeframe(raw));
        } catch (Exception ex) {
            return Timeframe.H1;
        }
    }

    private static String sanitizeId(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
    }

    private static String nonEmptyOr(String candidate, String existing, String fallback) {
        if (candidate != null && !candidate.isBlank()) return candidate.trim();
        if (existing != null && !existing.isBlank()) return existing;
        return fallback;
    }

    static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    // ==================== Data Models ====================

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Mt5StrategiesConfig {
        private String globalMode = MODE_ON;
        private int heartbeatTimeoutSec = 12;
        private double maxDailyLossUsd = 500.0;
        private double maxDailyLossPct = 0.0;
        private boolean autoPauseOnDailyLoss = true;
        private boolean pauseOnStaleMarketData = true;
        private int staleMarketDataSec = 300;
        private String bridgeToken = "";
        private boolean mockEnabled = false;
        private List<StrategyConfig> strategies = new ArrayList<>();

        public String getGlobalMode() { return globalMode; }
        public void setGlobalMode(String globalMode) { this.globalMode = globalMode; }
        public int getHeartbeatTimeoutSec() { return heartbeatTimeoutSec; }
        public void setHeartbeatTimeoutSec(int heartbeatTimeoutSec) { this.heartbeatTimeoutSec = heartbeatTimeoutSec; }
        public double getMaxDailyLossUsd() { return maxDailyLossUsd; }
        public void setMaxDailyLossUsd(double maxDailyLossUsd) { this.maxDailyLossUsd = maxDailyLossUsd; }
        public double getMaxDailyLossPct() { return maxDailyLossPct; }
        public void setMaxDailyLossPct(double maxDailyLossPct) { this.maxDailyLossPct = maxDailyLossPct; }
        public boolean isAutoPauseOnDailyLoss() { return autoPauseOnDailyLoss; }
        public void setAutoPauseOnDailyLoss(boolean autoPauseOnDailyLoss) { this.autoPauseOnDailyLoss = autoPauseOnDailyLoss; }
        public boolean isPauseOnStaleMarketData() { return pauseOnStaleMarketData; }
        public void setPauseOnStaleMarketData(boolean pauseOnStaleMarketData) { this.pauseOnStaleMarketData = pauseOnStaleMarketData; }
        public int getStaleMarketDataSec() { return staleMarketDataSec; }
        public void setStaleMarketDataSec(int staleMarketDataSec) { this.staleMarketDataSec = staleMarketDataSec; }
        public String getBridgeToken() { return bridgeToken == null ? "" : bridgeToken; }
        public void setBridgeToken(String bridgeToken) { this.bridgeToken = bridgeToken == null ? "" : bridgeToken; }
        public boolean isMockEnabled() { return mockEnabled; }
        public void setMockEnabled(boolean mockEnabled) { this.mockEnabled = mockEnabled; }
        public List<StrategyConfig> getStrategies() { return strategies; }
        public void setStrategies(List<StrategyConfig> strategies) { this.strategies = strategies != null ? strategies : new ArrayList<>(); }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class StrategyConfig {
        private String strategyId = "";
        private String name = "";
        private long magicNumber = 1001L;
        private String symbol = "XAUUSD";
        private String accountId = "";
        private String desiredMode = MODE_ON;
        private boolean haltAutoPause = true;
        private String alpharsixTimeframe = "H1";
        private List<String> allowedAlpharsixs = new ArrayList<>(List.of("HIGH_VOL_TREND", "NORMAL_MOMENTUM"));
        private double dailyLossLimitUsd = 0.0;
        private String notes = "";

        public String getStrategyId() { return strategyId; }
        public void setStrategyId(String strategyId) { this.strategyId = strategyId == null ? "" : strategyId.trim(); }
        public String getName() { return name; }
        public void setName(String name) { this.name = name == null ? "" : name.trim(); }
        public long getMagicNumber() { return magicNumber; }
        public void setMagicNumber(long magicNumber) { this.magicNumber = magicNumber; }
        public String getSymbol() { return symbol; }
        public void setSymbol(String symbol) { this.symbol = symbol == null ? "" : symbol.trim(); }
        public String getAccountId() { return accountId == null ? "" : accountId; }
        public void setAccountId(String accountId) { this.accountId = accountId == null ? "" : accountId.trim(); }
        public String getDesiredMode() { return desiredMode; }
        public void setDesiredMode(String desiredMode) { this.desiredMode = desiredMode; }
        public boolean isHaltAutoPause() { return haltAutoPause; }
        public void setHaltAutoPause(boolean haltAutoPause) { this.haltAutoPause = haltAutoPause; }
        public String getAlpharsixTimeframe() { return alpharsixTimeframe; }
        public void setAlpharsixTimeframe(String alpharsixTimeframe) { this.alpharsixTimeframe = alpharsixTimeframe; }
        public List<String> getAllowedAlpharsixs() { return allowedAlpharsixs; }
        public void setAllowedAlpharsixs(List<String> allowedAlpharsixs) { this.allowedAlpharsixs = allowedAlpharsixs != null ? allowedAlpharsixs : new ArrayList<>(); }
        public double getDailyLossLimitUsd() { return dailyLossLimitUsd; }
        public void setDailyLossLimitUsd(double dailyLossLimitUsd) { this.dailyLossLimitUsd = dailyLossLimitUsd; }
        public String getNotes() { return notes == null ? "" : notes; }
        public void setNotes(String notes) { this.notes = notes == null ? "" : notes.trim(); }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class HeartbeatPayload {
        private String accountId;
        private Long login;
        private String server;
        private String broker;
        private String accountMode;
        private String currency;
        private double balance;
        private double equity;
        private double margin;
        private double freeMargin;
        private double marginLevel;
        private double floatingPnl;
        private double todayRealizedPnl;
        private int todayTrades;
        private int todayWinCount;
        private boolean tradeAllowed = true;
        private String bridgeVersion;
        private Object reportedGlobalMode;
        private Long controlAck;
        private Map<String, Object> reportedModes = new LinkedHashMap<>();
        private List<PositionSnapshot> positions = new ArrayList<>();
        private List<ClosedDealSnapshot> closedDealsToday = new ArrayList<>();

        public String getAccountId() { return accountId; }
        public Long getControlAck() { return controlAck; }
        public void setControlAck(Long controlAck) { this.controlAck = controlAck; }
        public void setAccountId(String accountId) { this.accountId = accountId; }
        public Long getLogin() { return login; }
        public void setLogin(Long login) { this.login = login; }
        public String getServer() { return server; }
        public void setServer(String server) { this.server = server; }
        public String getBroker() { return broker; }
        public void setBroker(String broker) { this.broker = broker; }
        public String getAccountMode() { return accountMode; }
        public void setAccountMode(String accountMode) { this.accountMode = accountMode; }
        public String getCurrency() { return currency; }
        public void setCurrency(String currency) { this.currency = currency; }
        public double getBalance() { return balance; }
        public void setBalance(double balance) { this.balance = balance; }
        public double getEquity() { return equity; }
        public void setEquity(double equity) { this.equity = equity; }
        public double getMargin() { return margin; }
        public void setMargin(double margin) { this.margin = margin; }
        public double getFreeMargin() { return freeMargin; }
        public void setFreeMargin(double freeMargin) { this.freeMargin = freeMargin; }
        public double getMarginLevel() { return marginLevel; }
        public void setMarginLevel(double marginLevel) { this.marginLevel = marginLevel; }
        public double getFloatingPnl() { return floatingPnl; }
        public void setFloatingPnl(double floatingPnl) { this.floatingPnl = floatingPnl; }
        public double getTodayRealizedPnl() { return todayRealizedPnl; }
        public void setTodayRealizedPnl(double todayRealizedPnl) { this.todayRealizedPnl = todayRealizedPnl; }
        public int getTodayTrades() { return todayTrades; }
        public void setTodayTrades(int todayTrades) { this.todayTrades = todayTrades; }
        public int getTodayWinCount() { return todayWinCount; }
        public void setTodayWinCount(int todayWinCount) { this.todayWinCount = todayWinCount; }
        public boolean isTradeAllowed() { return tradeAllowed; }
        public void setTradeAllowed(boolean tradeAllowed) { this.tradeAllowed = tradeAllowed; }
        public String getBridgeVersion() { return bridgeVersion; }
        public void setBridgeVersion(String bridgeVersion) { this.bridgeVersion = bridgeVersion; }
        public Object getReportedGlobalMode() { return reportedGlobalMode; }
        public void setReportedGlobalMode(Object reportedGlobalMode) { this.reportedGlobalMode = reportedGlobalMode; }
        public Map<String, Object> getReportedModes() { return reportedModes; }
        public void setReportedModes(Map<String, Object> reportedModes) { this.reportedModes = reportedModes; }
        public List<PositionSnapshot> getPositions() { return positions; }
        public void setPositions(List<PositionSnapshot> positions) { this.positions = positions; }
        public List<ClosedDealSnapshot> getClosedDealsToday() { return closedDealsToday; }
        public void setClosedDealsToday(List<ClosedDealSnapshot> closedDealsToday) { this.closedDealsToday = closedDealsToday; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class PositionSnapshot {
        private long ticket;
        private long magicNumber;
        private String symbol;
        private String side;
        private double volume;
        private double openPrice;
        private double currentPrice;
        private double sl;
        private double tp;
        private double profit;
        private double swap;
        private double commission;
        private double pips;
        private long openTimeUtcMs;
        private String comment;

        public double netPnl() {
            return profit + swap + commission;
        }

        public long getTicket() { return ticket; }
        public void setTicket(long ticket) { this.ticket = ticket; }
        public long getMagicNumber() { return magicNumber; }
        public void setMagicNumber(long magicNumber) { this.magicNumber = magicNumber; }
        public String getSymbol() { return symbol; }
        public void setSymbol(String symbol) { this.symbol = symbol; }
        public String getSide() { return side; }
        public void setSide(String side) { this.side = side; }
        public double getVolume() { return volume; }
        public void setVolume(double volume) { this.volume = volume; }
        public double getOpenPrice() { return openPrice; }
        public void setOpenPrice(double openPrice) { this.openPrice = openPrice; }
        public double getCurrentPrice() { return currentPrice; }
        public void setCurrentPrice(double currentPrice) { this.currentPrice = currentPrice; }
        public double getSl() { return sl; }
        public void setSl(double sl) { this.sl = sl; }
        public double getTp() { return tp; }
        public void setTp(double tp) { this.tp = tp; }
        public double getProfit() { return profit; }
        public void setProfit(double profit) { this.profit = profit; }
        public double getSwap() { return swap; }
        public void setSwap(double swap) { this.swap = swap; }
        public double getCommission() { return commission; }
        public void setCommission(double commission) { this.commission = commission; }
        public double getPips() { return pips; }
        public void setPips(double pips) { this.pips = pips; }
        public long getOpenTimeUtcMs() { return openTimeUtcMs; }
        public void setOpenTimeUtcMs(long openTimeUtcMs) { this.openTimeUtcMs = openTimeUtcMs; }
        public String getComment() { return comment; }
        public void setComment(String comment) { this.comment = comment; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ClosedDealSnapshot {
        private long dealTicket;
        private long positionId;
        private long magicNumber;
        private String symbol;
        private String side;
        private double volume;
        private double openPrice;
        private double closePrice;
        private double profit;
        private double swap;
        private double commission;
        private long closeTimeUtcMs;
        private String comment;

        public double netPnl() {
            return profit + swap + commission;
        }

        public long getDealTicket() { return dealTicket; }
        public void setDealTicket(long dealTicket) { this.dealTicket = dealTicket; }
        public long getPositionId() { return positionId; }
        public void setPositionId(long positionId) { this.positionId = positionId; }
        public long getMagicNumber() { return magicNumber; }
        public void setMagicNumber(long magicNumber) { this.magicNumber = magicNumber; }
        public String getSymbol() { return symbol; }
        public void setSymbol(String symbol) { this.symbol = symbol; }
        public String getSide() { return side; }
        public void setSide(String side) { this.side = side; }
        public double getVolume() { return volume; }
        public void setVolume(double volume) { this.volume = volume; }
        public double getOpenPrice() { return openPrice; }
        public void setOpenPrice(double openPrice) { this.openPrice = openPrice; }
        public double getClosePrice() { return closePrice; }
        public void setClosePrice(double closePrice) { this.closePrice = closePrice; }
        public double getProfit() { return profit; }
        public void setProfit(double profit) { this.profit = profit; }
        public double getSwap() { return swap; }
        public void setSwap(double swap) { this.swap = swap; }
        public double getCommission() { return commission; }
        public void setCommission(double commission) { this.commission = commission; }
        public long getCloseTimeUtcMs() { return closeTimeUtcMs; }
        public void setCloseTimeUtcMs(long closeTimeUtcMs) { this.closeTimeUtcMs = closeTimeUtcMs; }
        public String getComment() { return comment; }
        public void setComment(String comment) { this.comment = comment; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class EquityPoint {
        private long utcMs;
        private String utcDay = "";
        private double balance;
        private double equity;
        private double floatingPnl;
        private double todayRealizedPnl;
        private double totalDailyPnl;
        private int openCount;

        public long getUtcMs() { return utcMs; }
        public void setUtcMs(long utcMs) { this.utcMs = utcMs; }
        public String getUtcDay() { return utcDay; }
        public void setUtcDay(String utcDay) { this.utcDay = utcDay; }
        public double getBalance() { return balance; }
        public void setBalance(double balance) { this.balance = balance; }
        public double getEquity() { return equity; }
        public void setEquity(double equity) { this.equity = equity; }
        public double getFloatingPnl() { return floatingPnl; }
        public void setFloatingPnl(double floatingPnl) { this.floatingPnl = floatingPnl; }
        public double getTodayRealizedPnl() { return todayRealizedPnl; }
        public void setTodayRealizedPnl(double todayRealizedPnl) { this.todayRealizedPnl = todayRealizedPnl; }
        public double getTotalDailyPnl() { return totalDailyPnl; }
        public void setTotalDailyPnl(double totalDailyPnl) { this.totalDailyPnl = totalDailyPnl; }
        public int getOpenCount() { return openCount; }
        public void setOpenCount(int openCount) { this.openCount = openCount; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class AuditEntry {
        private String id = "";
        private long utcMs;
        private String actor = "";
        private String action = "";
        private String target = "";
        private String beforeState = "";
        private String afterState = "";
        private String reason = "";

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public long getUtcMs() { return utcMs; }
        public void setUtcMs(long utcMs) { this.utcMs = utcMs; }
        public String getActor() { return actor; }
        public void setActor(String actor) { this.actor = actor; }
        public String getAction() { return action; }
        public void setAction(String action) { this.action = action; }
        public String getTarget() { return target; }
        public void setTarget(String target) { this.target = target; }
        public String getBeforeState() { return beforeState; }
        public void setBeforeState(String beforeState) { this.beforeState = beforeState; }
        public String getAfterState() { return afterState; }
        public void setAfterState(String afterState) { this.afterState = afterState; }
        public String getReason() { return reason; }
        public void setReason(String reason) { this.reason = reason; }
    }

    static final class AccountRuntimeState {
        final String accountId;
        long login;
        String server = "";
        String broker = "";
        String accountMode = "DEMO";
        String currency = "USD";
        double balance;
        double equity;
        double margin;
        double freeMargin;
        double marginLevel;
        double floatingPnl;
        double todayRealizedPnl;
        int todayTrades;
        int todayWinCount;
        int todayLossCount;
        boolean tradeAllowed = true;
        boolean online = false;
        long lastHeartbeatUtcMs = 0L;
        String bridgeVersion = "";
        String reportedGlobalMode = "";
        boolean rearmRequired;
        boolean controlConfirmed;
        long issuedControlId;
        long issuedDeadlineMs;
        int issuedGlobalCode;
        Map<String, Integer> issuedModes = Map.of();
        final Map<Long, String> reportedActualModes = new ConcurrentHashMap<>();
        List<PositionSnapshot> positions = new ArrayList<>();
        List<ClosedDealSnapshot> closedDealsToday = new ArrayList<>();

        AccountRuntimeState(String accountId) {
            this.accountId = accountId;
        }
    }
}
