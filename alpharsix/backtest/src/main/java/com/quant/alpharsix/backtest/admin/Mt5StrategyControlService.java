package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.common.spi.StrategyRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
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
import java.util.concurrent.ThreadLocalRandom;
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
    private static final String MOCK_ACCOUNT_ID = "DEMO_MOCK_88001";
    private static final int MAX_EQUITY_POINTS = 720;
    private static final int MAX_AUDIT_ENTRIES = 250;
    private static final long SSE_PNL_MIN_INTERVAL_MS = 1000L;
    private static final long EQUITY_POINT_MIN_INTERVAL_MS = 5000L;
    public static final String REDIS_ACCOUNT_PREFIX = "mt5:account:";
    public static final String REDIS_POSITIONS_PREFIX = "mt5:positions:";
    public static final String REDIS_EQUITY_CURVES_KEY = "mt5:equity_curves";
    private static final Duration EQUITY_CURVES_TTL = Duration.ofHours(48);

    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();
    private static final ObjectMapper COMPACT_JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.json();
    private static final ObjectMapper YAML = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml();

    private final Path configYamlPath;
    private final Path auditJsonlPath;
    private final Path equityCurvePath;
    private final AdminEventBus eventBus;
    private final Consumer<String> riskAlertSink;
    private final HotStateStore hotStateStore;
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
    private final Map<Long, Integer> mockActualModes = new ConcurrentHashMap<>();
    private final Map<Long, Integer> mockPendingModes = new ConcurrentHashMap<>();
    private double mockXauPrice = 2662.40;
    private double mockUsdjpyPrice = 152.380;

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
        this.configYamlPath = configYamlPath;
        this.auditJsonlPath = outputDir.resolve("mt5_audit.jsonl");
        this.equityCurvePath = outputDir.resolve("mt5_equity_curve.json");
        this.eventBus = eventBus;
        this.riskAlertSink = riskAlertSink;
        this.hotStateStore = hotStateStore != null ? hotStateStore : HotStateStore.noop();
        this.config = loadOrInitConfig();
        loadAuditHistory();
        loadEquityCurves();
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

            // Build effective modes for every configured strategy matching this account
            Map<String, Integer> effectiveCodeMap = new LinkedHashMap<>();
            Map<String, String> effectiveNameMap = new LinkedHashMap<>();
            StringBuilder csv = new StringBuilder();

            for (StrategyConfig st : config.getStrategies()) {
                if (!matchesAccount(st, accountId)) continue;
                EffectiveResolution res = resolveEffective(st, acc);
                String magicKey = String.valueOf(st.getMagicNumber());
                int code = modeToCode(res.effectiveMode());
                effectiveCodeMap.merge(magicKey, code, Math::min);

                String nowActual = acc.reportedActualModes.get(st.getMagicNumber());
                String oldActual = prevActual.get(st.getMagicNumber());
                switchJustSynced |= nowActual != null && nowActual.equals(res.effectiveMode())
                        && (!wasConfirmed || !nowActual.equals(oldActual));
            }
            effectiveCodeMap.forEach((magic, code) -> {
                if (!csv.isEmpty()) csv.append(';');
                csv.append(magic).append('=').append(code);
                effectiveNameMap.put(magic, normalizeEffectiveMode(code));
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

            List<Map<String, Object>> accountSummaries = new ArrayList<>();
            List<AccountRuntimeState> sortedAccounts = new ArrayList<>(accounts.values());
            sortedAccounts.sort(Comparator.comparing(a -> a.accountId));

            AccountRuntimeState activeAcc = null;
            for (AccountRuntimeState a : sortedAccounts) {
                Map<String, Object> sum = buildAccountSummary(a, nowMs);
                accountSummaries.add(sum);
                if (requestedAccountId != null && !requestedAccountId.isBlank()
                        && requestedAccountId.equalsIgnoreCase(a.accountId)) {
                    activeAcc = a;
                }
            }
            if (activeAcc == null && !sortedAccounts.isEmpty()) {
                activeAcc = sortedAccounts.stream().filter(a -> a.online).findFirst().orElse(sortedAccounts.get(0));
            }

            // Build magic -> strategy lookup
            Map<Long, StrategyConfig> magicToStrategy = new HashMap<>();
            for (StrategyConfig st : config.getStrategies()) {
                magicToStrategy.put(st.getMagicNumber(), st);
            }

            // Aggregate per-strategy live stats from active account
            Map<Long, List<PositionSnapshot>> posByMagic = new HashMap<>();
            Map<Long, List<ClosedDealSnapshot>> dealsByMagic = new HashMap<>();
            if (activeAcc != null) {
                for (PositionSnapshot p : activeAcc.positions) {
                    posByMagic.computeIfAbsent(p.getMagicNumber(), k -> new ArrayList<>()).add(p);
                }
                for (ClosedDealSnapshot d : activeAcc.closedDealsToday) {
                    dealsByMagic.computeIfAbsent(d.getMagicNumber(), k -> new ArrayList<>()).add(d);
                }
            }

            List<Map<String, Object>> strategyRows = new ArrayList<>();
            for (StrategyConfig st : config.getStrategies()) {
                EffectiveResolution res = resolveEffective(st, activeAcc);
                List<PositionSnapshot> stPos = posByMagic.getOrDefault(st.getMagicNumber(), List.of());
                List<ClosedDealSnapshot> stDeals = dealsByMagic.getOrDefault(st.getMagicNumber(), List.of());

                double buyLots = 0.0, sellLots = 0.0, floatPnl = 0.0;
                for (PositionSnapshot p : stPos) {
                    if ("BUY".equalsIgnoreCase(p.getSide())) buyLots += p.getVolume();
                    else sellLots += p.getVolume();
                    floatPnl += p.netPnl();
                }
                double realizedToday = 0.0;
                int wins = 0;
                for (ClosedDealSnapshot d : stDeals) {
                    double np = d.netPnl();
                    realizedToday += np;
                    if (np > 0.0001) wins++;
                }

                String actualMode = activeAcc != null && matchesAccount(st, activeAcc.accountId)
                        ? activeAcc.reportedActualModes.get(st.getMagicNumber()) : null;
                String syncStatus;
                if (activeAcc == null || !activeAcc.online) {
                    syncStatus = "OFFLINE";
                } else if (actualMode == null) {
                    syncStatus = "UNBOUND";
                } else if (activeAcc.controlConfirmed && actualMode.equals(res.effectiveMode())) {
                    syncStatus = "SYNCED";
                } else {
                    syncStatus = "SYNCING";
                }

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("strategyId", st.getStrategyId());
                row.put("name", st.getName());
                row.put("magicNumber", st.getMagicNumber());
                row.put("symbol", st.getSymbol());
                row.put("accountId", st.getAccountId());
                row.put("desiredMode", st.getDesiredMode());
                row.put("effectiveMode", res.effectiveMode());
                row.put("effectiveModeCode", modeToCode(res.effectiveMode()));
                row.put("effectiveReason", res.reason());
                row.put("actualMode", actualMode);
                row.put("syncStatus", syncStatus);
                row.put("haltAutoPause", st.isHaltAutoPause());
                row.put("alpharsixTimeframe", st.getAlpharsixTimeframe());
                row.put("allowedAlpharsixs", new ArrayList<>(st.getAllowedAlpharsixs()));
                row.put("dailyLossLimitUsd", st.getDailyLossLimitUsd());
                row.put("notes", st.getNotes());
                row.put("globalVarKey", "MR_MODE_" + st.getMagicNumber());
                row.put("openPositionsCount", stPos.size());
                row.put("buyLots", round2(buyLots));
                row.put("sellLots", round2(sellLots));
                row.put("netLots", round2(buyLots - sellLots));
                row.put("floatingPnl", round2(floatPnl));
                row.put("todayRealizedPnl", round2(realizedToday));
                row.put("todayTotalPnl", round2(realizedToday + floatPnl));
                row.put("todayTrades", stDeals.size());
                row.put("todayWinRate", stDeals.isEmpty() ? null : round2((wins * 100.0) / stDeals.size()));
                row.put("symbolAlpharsixs", buildSymbolAlpharsixBadges(st.getSymbol()));
                strategyRows.add(row);
            }

            // Enriched open positions + per-symbol exposure
            List<Map<String, Object>> positionRows = new ArrayList<>();
            Map<String, double[]> exposureAgg = new LinkedHashMap<>(); // [buyLots, sellLots, floatPnl, count]
            if (activeAcc != null) {
                for (PositionSnapshot p : activeAcc.positions) {
                    StrategyConfig matched = magicToStrategy.get(p.getMagicNumber());
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ticket", p.getTicket());
                    row.put("magicNumber", p.getMagicNumber());
                    row.put("strategyId", matched != null ? matched.getStrategyId() : "");
                    row.put("strategyName", matched != null ? matched.getName() : ("Magic " + p.getMagicNumber()));
                    row.put("symbol", p.getSymbol());
                    row.put("side", p.getSide());
                    row.put("volume", round2(p.getVolume()));
                    row.put("openPrice", p.getOpenPrice());
                    row.put("currentPrice", p.getCurrentPrice());
                    row.put("sl", p.getSl());
                    row.put("tp", p.getTp());
                    row.put("profit", round2(p.getProfit()));
                    row.put("swap", round2(p.getSwap()));
                    row.put("commission", round2(p.getCommission()));
                    row.put("netPnl", round2(p.netPnl()));
                    row.put("pips", round1(p.getPips()));
                    row.put("openTimeUtcMs", p.getOpenTimeUtcMs());
                    row.put("holdingSec", p.getOpenTimeUtcMs() > 0 ? Math.max(0L, (nowMs - p.getOpenTimeUtcMs()) / 1000L) : 0L);
                    row.put("comment", p.getComment() == null ? "" : p.getComment());
                    positionRows.add(row);

                    double[] agg = exposureAgg.computeIfAbsent(p.getSymbol(), k -> new double[4]);
                    if ("BUY".equalsIgnoreCase(p.getSide())) agg[0] += p.getVolume();
                    else agg[1] += p.getVolume();
                    agg[2] += p.netPnl();
                    agg[3] += 1;
                }
            }
            positionRows.sort((a, b) -> Long.compare(
                    ((Number) b.get("openTimeUtcMs")).longValue(),
                    ((Number) a.get("openTimeUtcMs")).longValue()));

            List<Map<String, Object>> exposureRows = new ArrayList<>();
            for (Map.Entry<String, double[]> e : exposureAgg.entrySet()) {
                double[] v = e.getValue();
                Map<String, Object> er = new LinkedHashMap<>();
                er.put("symbol", e.getKey());
                er.put("buyLots", round2(v[0]));
                er.put("sellLots", round2(v[1]));
                er.put("netLots", round2(v[0] - v[1]));
                er.put("floatingPnl", round2(v[2]));
                er.put("positionCount", (int) v[3]);
                exposureRows.add(er);
            }

            List<Map<String, Object>> closedDealRows = new ArrayList<>();
            if (activeAcc != null) {
                for (ClosedDealSnapshot d : activeAcc.closedDealsToday) {
                    StrategyConfig matched = magicToStrategy.get(d.getMagicNumber());
                    Map<String, Object> dr = new LinkedHashMap<>();
                    dr.put("dealTicket", d.getDealTicket());
                    dr.put("positionId", d.getPositionId());
                    dr.put("magicNumber", d.getMagicNumber());
                    dr.put("strategyName", matched != null ? matched.getName() : ("Magic " + d.getMagicNumber()));
                    dr.put("symbol", d.getSymbol());
                    dr.put("side", d.getSide());
                    dr.put("volume", round2(d.getVolume()));
                    dr.put("openPrice", d.getOpenPrice());
                    dr.put("closePrice", d.getClosePrice());
                    dr.put("profit", round2(d.getProfit()));
                    dr.put("swap", round2(d.getSwap()));
                    dr.put("commission", round2(d.getCommission()));
                    dr.put("netPnl", round2(d.netPnl()));
                    dr.put("closeTimeUtcMs", d.getCloseTimeUtcMs());
                    dr.put("comment", d.getComment() == null ? "" : d.getComment());
                    closedDealRows.add(dr);
                }
            }

            List<EquityPoint> curve = activeAcc != null
                    ? new ArrayList<>(equityCurvesByAccount.getOrDefault(activeAcc.accountId, List.of()))
                    : List.of();

            Map<String, Object> cfgView = new LinkedHashMap<>();
            cfgView.put("globalMode", config.getGlobalMode());
            cfgView.put("controlRearmRequired", activeAcc != null && activeAcc.rearmRequired);
            cfgView.put("controlRearmAvailable", activeAcc != null && activeAcc.online
                    && activeAcc.controlConfirmed && activeAcc.rearmRequired);
            cfgView.put("heartbeatTimeoutSec", config.getHeartbeatTimeoutSec());
            cfgView.put("maxDailyLossUsd", config.getMaxDailyLossUsd());
            cfgView.put("maxDailyLossPct", config.getMaxDailyLossPct());
            cfgView.put("autoPauseOnDailyLoss", config.isAutoPauseOnDailyLoss());
            cfgView.put("pauseOnStaleMarketData", config.isPauseOnStaleMarketData());
            cfgView.put("staleMarketDataSec", config.getStaleMarketDataSec());
            cfgView.put("marketDataStale", marketDataStale);
            cfgView.put("marketDataAgeSec", marketDataAgeSec >= 0 ? marketDataAgeSec : null);
            cfgView.put("marketDataStaleReason", marketDataStaleReason);
            cfgView.put("mockEnabled", config.isMockEnabled());
            cfgView.put("configVersion", configVersion.get());
            cfgView.put("tokenRequired", !expectedBridgeToken().isEmpty());

            Map<String, Object> bridgeInfo = new LinkedHashMap<>();
            bridgeInfo.put("heartbeatUrl", "http://127.0.0.1:8088/api/mt5/bridge/heartbeat");
            bridgeInfo.put("directApiUrl", "http://127.0.0.1:8089/api/mt5/bridge/heartbeat");
            bridgeInfo.put("tokenRequired", !expectedBridgeToken().isEmpty());
            bridgeInfo.put("bridgeScriptPath", "scripts/mql5/AlpharsixBridgeEA.mq5");
            bridgeInfo.put("includeHeaderPath", "scripts/mql5/AlpharsixSwitchClient.mqh");

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("serverUtcMs", nowMs);
            out.put("config", cfgView);
            out.put("accounts", accountSummaries);
            out.put("activeAccount", activeAcc != null ? buildAccountSummary(activeAcc, nowMs) : null);
            out.put("strategies", strategyRows);
            out.put("positions", positionRows);
            out.put("symbolExposure", exposureRows);
            out.put("closedDealsToday", closedDealRows);
            out.put("equityCurve", curve);
            out.put("auditLog", new ArrayList<>(auditLog));
            out.put("bridgeInfo", bridgeInfo);
            return out;
        }
    }

    public Map<String, Object> updateGlobalSettings(Map<String, Object> patch) throws IOException {
        synchronized (stateLock) {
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
            boolean prev = config.isMockEnabled();
            config.setMockEnabled(enabled);
            saveConfigLocked();
            if (!enabled) {
                accounts.remove(MOCK_ACCOUNT_ID);
                equityCurvesByAccount.remove(MOCK_ACCOUNT_ID);
                mockActualModes.clear();
                mockPendingModes.clear();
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
            StringBuilder vars = new StringBuilder();
            for (StrategyConfig st : config.getStrategies()) {
                vars.append("// ").append(st.getName()).append(" (").append(st.getSymbol())
                        .append("): Magic=").append(st.getMagicNumber())
                        .append(" -> GlobalVariable \"MR_MODE_").append(st.getMagicNumber()).append("\"\n");
            }
            String snippet = """
                    // 1. 将 scripts/mql5/AlpharsixSwitchClient.mqh 复制到 MT5 的 MQL5/Include/ 目录
                    // 2. 在你的业务 EA (.mq5) 顶部引入头文件：
                    #include <AlpharsixSwitchClient.mqh>

                    // 3. 保持已有持仓保护独立运行，在开仓前检查权限：
                    void OnTick()
                    {
                       // ... 这里保留你原有的已有持仓止损 / 移动止盈管理逻辑 ...

                       // 开新仓之前校验是否允许开单（PAUSE_NEW / HALT 熔断 / 日亏保护时自动拦截）
                       if (!AlpharsixCanOpenNewTrade(InpMagic)) return;

                       // ... 原有开新仓逻辑 ...
                    }
                    """;
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("heartbeatUrl", "http://127.0.0.1:8088/api/mt5/bridge/heartbeat");
            res.put("allowedUrlEntry", "http://127.0.0.1:8088");
            res.put("strategyVarList", vars.toString());
            res.put("mql5Snippet", snippet);
            return res;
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

    @SuppressWarnings("unchecked")
    private void runMockHeartbeatTick() {
        long nowMs = System.currentTimeMillis();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        mockXauPrice = round2(mockXauPrice + (rnd.nextDouble() - 0.495) * 0.45);
        mockUsdjpyPrice = round3(mockUsdjpyPrice + (rnd.nextDouble() - 0.5) * 0.025);

        // Apply previously pending modes as now-confirmed actual modes (simulating 1-tick bridge sync)
        mockActualModes.putAll(mockPendingModes);

        HeartbeatPayload hb = new HeartbeatPayload();
        hb.setAccountId(MOCK_ACCOUNT_ID);
        hb.setLogin(88001L);
        hb.setServer("Demo-Local-Simulator");
        hb.setBroker("MT5 Built-in Simulator");
        hb.setAccountMode("DEMO");
        hb.setCurrency("USD");
        hb.setBalance(10000.00);
        hb.setMargin(485.20);
        hb.setTradeAllowed(true);
        hb.setBridgeVersion("MOCK-1.0");

        List<PositionSnapshot> positions = new ArrayList<>();
        PositionSnapshot p1 = new PositionSnapshot();
        p1.setTicket(900101L);
        p1.setMagicNumber(1001L);
        p1.setSymbol("XAUUSD");
        p1.setSide("BUY");
        p1.setVolume(0.20);
        p1.setOpenPrice(2656.80);
        p1.setCurrentPrice(mockXauPrice);
        p1.setSl(2648.00);
        p1.setTp(2678.00);
        p1.setProfit(round2((mockXauPrice - 2656.80) * 20.0));
        p1.setSwap(-1.20);
        p1.setCommission(-1.40);
        p1.setPips(round1((mockXauPrice - 2656.80) * 10.0));
        p1.setOpenTimeUtcMs(nowMs - 42 * 60_000L);
        p1.setComment("xau-trend-breakout");
        positions.add(p1);

        PositionSnapshot p2 = new PositionSnapshot();
        p2.setTicket(900102L);
        p2.setMagicNumber(1002L);
        p2.setSymbol("XAUUSD");
        p2.setSide("SELL");
        p2.setVolume(0.10);
        p2.setOpenPrice(2660.10);
        p2.setCurrentPrice(mockXauPrice);
        p2.setSl(2669.50);
        p2.setTp(2651.00);
        p2.setProfit(round2((2660.10 - mockXauPrice) * 10.0));
        p2.setSwap(0.0);
        p2.setCommission(-0.70);
        p2.setPips(round1((2660.10 - mockXauPrice) * 10.0));
        p2.setOpenTimeUtcMs(nowMs - 17 * 60_000L);
        p2.setComment("xau-range-reversion");
        positions.add(p2);

        PositionSnapshot p3 = new PositionSnapshot();
        p3.setTicket(900103L);
        p3.setMagicNumber(2001L);
        p3.setSymbol("USDJPY");
        p3.setSide("BUY");
        p3.setVolume(0.30);
        p3.setOpenPrice(152.120);
        p3.setCurrentPrice(mockUsdjpyPrice);
        p3.setSl(151.650);
        p3.setTp(153.100);
        p3.setProfit(round2(((mockUsdjpyPrice - 152.120) / mockUsdjpyPrice) * 30000.0));
        p3.setSwap(0.85);
        p3.setCommission(-2.10);
        p3.setPips(round1((mockUsdjpyPrice - 152.120) * 100.0));
        p3.setOpenTimeUtcMs(nowMs - 95 * 60_000L);
        p3.setComment("usdjpy-h1-swing");
        positions.add(p3);

        double floatSum = positions.stream().mapToDouble(PositionSnapshot::netPnl).sum();
        hb.setPositions(positions);
        hb.setFloatingPnl(round2(floatSum));
        hb.setEquity(round2(10000.00 + floatSum));
        hb.setFreeMargin(round2(hb.getEquity() - hb.getMargin()));
        hb.setMarginLevel(round2((hb.getEquity() / hb.getMargin()) * 100.0));

        List<ClosedDealSnapshot> deals = new ArrayList<>();
        deals.add(mockDeal(800201L, 1001L, "XAUUSD", "BUY", 0.20, 2644.20, 2652.90, 174.00, -1.40, nowMs - 4 * 3600_000L));
        deals.add(mockDeal(800202L, 1002L, "XAUUSD", "SELL", 0.10, 2655.40, 2659.10, -37.00, -0.70, nowMs - 3 * 3600_000L));
        deals.add(mockDeal(800203L, 2001L, "USDJPY", "BUY", 0.20, 151.850, 152.260, 53.85, -1.40, nowMs - 2 * 3600_000L));
        hb.setClosedDealsToday(deals);

        Map<String, Object> reported = new LinkedHashMap<>();
        for (Map.Entry<Long, Integer> e : mockActualModes.entrySet()) {
            reported.put(String.valueOf(e.getKey()), e.getValue());
        }
        hb.setReportedModes(reported);

        AccountRuntimeState mock = accounts.get(MOCK_ACCOUNT_ID);
        if (mock != null) {
            hb.setControlAck(mock.issuedControlId);
            hb.setReportedGlobalMode(mock.issuedGlobalCode);
        }
        Map<String, Object> resp = processHeartbeat(hb, true);
        Object effObj = resp.get("effectiveModes");
        if (effObj instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                try {
                    long magic = Long.parseLong(String.valueOf(e.getKey()));
                    int code = ((Number) e.getValue()).intValue();
                    mockPendingModes.put(magic, code);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private ClosedDealSnapshot mockDeal(
            long ticket, long magic, String symbol, String side, double vol,
            double open, double close, double profit, double comm, long closeMs
    ) {
        ClosedDealSnapshot d = new ClosedDealSnapshot();
        d.setDealTicket(ticket);
        d.setPositionId(ticket);
        d.setMagicNumber(magic);
        d.setSymbol(symbol);
        d.setSide(side);
        d.setVolume(vol);
        d.setOpenPrice(open);
        d.setClosePrice(close);
        d.setProfit(profit);
        d.setCommission(comm);
        d.setSwap(0.0);
        d.setCloseTimeUtcMs(closeMs);
        d.setComment("sim-closed");
        return d;
    }

    // ==================== Effective Mode & Risk Helpers ====================

    private record EffectiveResolution(String effectiveMode, String reason) {}

    private EffectiveResolution resolveEffective(StrategyConfig st, AccountRuntimeState acc) {
        String desired = normalizeStrategyMode(st.getDesiredMode());
        String effective;
        String reason;

        if (MODE_OFF.equals(desired)) {
            effective = MODE_OFF;
            reason = "人工关闭策略";
        } else if (MODE_PAUSE_NEW.equals(desired)) {
            effective = MODE_PAUSE_NEW;
            reason = "人工设为只平不开";
        } else if (MODE_AUTO_ALPHARSIX.equals(desired)) {
            if (config.isPauseOnStaleMarketData() && marketDataStale) {
                effective = MODE_PAUSE_NEW;
                reason = "行情源陈旧保护（" + (marketDataStaleReason.isBlank() ? "数据滞后" : marketDataStaleReason) + "）";
            } else {
                SyncedSnapshot synced = autoSnapshotsBySymbol.get(st.getSymbol());
                long nowMs = System.currentTimeMillis();
                if (synced == null || synced.lastBarUtcMs() > nowMs
                        || nowMs - synced.lastBarUtcMs() >= 1000L * config.getStaleMarketDataSec()) {
                    effective = MODE_PAUSE_NEW;
                    reason = "行情联动待命（该品种暂无已验证的新鲜行情）";
                } else {
                    MultiTimeframeSnapshot snap = synced.snapshot();
                    Timeframe tf = parseTimeframe(st.getAlpharsixTimeframe());
                    TimeframeAlpharsixState tfState = snap.states() != null ? snap.states().get(tf) : null;
                    if (tfState == null || tfState.alpharsix() == null) {
                        effective = MODE_PAUSE_NEW;
                        reason = "行情联动待命（" + tf.name() + " 周期未就绪）";
                    } else {
                        String regName = tfState.alpharsix().name();
                        if (st.getAllowedAlpharsixs().contains(regName)) {
                            effective = MODE_ON;
                            reason = "行情联动放行（" + tf.name() + ":" + regName + "）";
                        } else {
                            effective = MODE_PAUSE_NEW;
                            reason = "行情联动抑制（" + tf.name() + ":" + regName + "）";
                        }
                    }
                }
            }
        } else {
            effective = MODE_ON;
            reason = "人工开启";
        }

        // Level 1: Global master switch override
        String global = config.getGlobalMode();
        if (MODE_OFF.equals(global)) {
            return new EffectiveResolution(MODE_OFF, "全局总开关已关闭");
        }
        if (MODE_PAUSE_NEW.equals(global) && MODE_ON.equals(effective)) {
            return new EffectiveResolution(MODE_PAUSE_NEW, "全局总开关处于只平不开");
        }

        // Level 2: MICRO HALT auto-pause guardrail
        if (st.isHaltAutoPause() && MODE_ON.equals(effective)) {
            MultiTimeframeSnapshot snap = latestSnapshotsBySymbol.get(st.getSymbol());
            if (snap != null) {
                TimeframeAlpharsixState micro = snap.states() != null ? snap.states().get(Timeframe.MICRO) : null;
                if (snap.executionHaltActive() || (micro != null && micro.alpharsix() == MarketAlpharsix.HALT)) {
                    return new EffectiveResolution(MODE_PAUSE_NEW, "MICRO HALT 熔断自动暂停开新仓");
                }
            }
        }

        // Level 3: Daily loss guardrails
        if (acc != null && config.isAutoPauseOnDailyLoss() && MODE_ON.equals(effective)) {
            double accDailyTotal = acc.todayRealizedPnl + acc.floatingPnl;
            if (isAccountDailyLossBreached(acc, accDailyTotal)) {
                return new EffectiveResolution(MODE_PAUSE_NEW, "触及账户日内亏损红线，自动只平不开");
            }
            if (st.getDailyLossLimitUsd() > 0) {
                double stDaily = computeStrategyDailyPnl(acc, st.getMagicNumber());
                if (stDaily <= -st.getDailyLossLimitUsd()) {
                    return new EffectiveResolution(MODE_PAUSE_NEW,
                            String.format(Locale.ROOT, "触及单策略日亏上限 (%.2f <= -%.2f)", stDaily, st.getDailyLossLimitUsd()));
                }
            }
        }

        if (acc != null && acc.rearmRequired && MODE_ON.equals(effective)) {
            return new EffectiveResolution(MODE_PAUSE_NEW, "桥接等待在线重新授权");
        }
        return new EffectiveResolution(effective, reason);
    }

    private boolean isAccountDailyLossBreached(AccountRuntimeState acc, double dailyTotalPnl) {
        if (config.getMaxDailyLossUsd() > 0 && dailyTotalPnl <= -config.getMaxDailyLossUsd()) {
            return true;
        }
        if (config.getMaxDailyLossPct() > 0 && acc.balance > 0) {
            double pctLoss = (-dailyTotalPnl / acc.balance) * 100.0;
            return pctLoss >= config.getMaxDailyLossPct();
        }
        return false;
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

    private Map<String, Object> buildSymbolAlpharsixBadges(String symbol) {
        Map<String, Object> badges = new LinkedHashMap<>();
        MultiTimeframeSnapshot snap = latestSnapshotsBySymbol.get(normalizeSymbol(symbol));
        if (snap == null || snap.states() == null) {
            return badges;
        }
        for (Timeframe tf : List.of(Timeframe.MICRO, Timeframe.M15, Timeframe.H1, Timeframe.H4)) {
            TimeframeAlpharsixState st = snap.states().get(tf);
            if (st != null && st.alpharsix() != null) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("alpharsix", st.alpharsix().name());
                m.put("direction", st.direction() != null ? st.direction().name() : "NEUTRAL");
                m.put("haltActive", snap.executionHaltActive() || st.alpharsix() == MarketAlpharsix.HALT);
                badges.put(tf.name(), m);
            }
        }
        return badges;
    }

    private Map<String, Object> buildAccountSummary(AccountRuntimeState acc, long nowMs) {
        double dailyTotal = round2(acc.todayRealizedPnl + acc.floatingPnl);
        double floatPct = acc.balance > 0 ? round2((acc.floatingPnl / acc.balance) * 100.0) : 0.0;
        double dailyPct = acc.balance > 0 ? round2((dailyTotal / acc.balance) * 100.0) : 0.0;
        double buyLots = 0.0, sellLots = 0.0;
        for (PositionSnapshot p : acc.positions) {
            if ("BUY".equalsIgnoreCase(p.getSide())) buyLots += p.getVolume();
            else sellLots += p.getVolume();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accountId", acc.accountId);
        m.put("login", acc.login);
        m.put("server", acc.server);
        m.put("broker", acc.broker);
        m.put("accountMode", acc.accountMode);
        m.put("currency", acc.currency);
        m.put("balance", round2(acc.balance));
        m.put("equity", round2(acc.equity));
        m.put("margin", round2(acc.margin));
        m.put("freeMargin", round2(acc.freeMargin));
        m.put("marginLevel", round2(acc.marginLevel));
        m.put("floatingPnl", round2(acc.floatingPnl));
        m.put("floatingPnlPct", floatPct);
        m.put("todayRealizedPnl", round2(acc.todayRealizedPnl));
        m.put("todayTotalPnl", dailyTotal);
        m.put("todayTotalPnlPct", dailyPct);
        m.put("todayTrades", acc.todayTrades);
        m.put("todayWinCount", acc.todayWinCount);
        m.put("todayLossCount", acc.todayLossCount);
        m.put("todayWinRate", acc.todayTrades > 0 ? round2((acc.todayWinCount * 100.0) / acc.todayTrades) : null);
        m.put("openPositionsCount", acc.positions.size());
        m.put("totalLots", round2(buyLots + sellLots));
        m.put("buyLots", round2(buyLots));
        m.put("sellLots", round2(sellLots));
        m.put("netLots", round2(buyLots - sellLots));
        m.put("tradeAllowed", acc.tradeAllowed);
        m.put("online", acc.online);
        m.put("lastHeartbeatUtcMs", acc.lastHeartbeatUtcMs);
        m.put("heartbeatAgeSec", acc.lastHeartbeatUtcMs > 0 ? Math.max(0L, (nowMs - acc.lastHeartbeatUtcMs) / 1000L) : -1L);
        m.put("bridgeVersion", acc.bridgeVersion);
        m.put("dailyLossBreached", dailyLossTriggeredByAccount.getOrDefault(acc.accountId, false));
        return m;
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

    // ==================== Persistence Helpers ====================

    private Mt5StrategiesConfig loadOrInitConfig() {
        try {
            if (Files.exists(configYamlPath)) {
                Mt5StrategiesConfig loaded = YAML.readValue(configYamlPath.toFile(), Mt5StrategiesConfig.class);
                if (loaded != null) {
                    normalizeConfig(loaded);
                    return loaded;
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to parse {}, falling back to defaults: {}", configYamlPath, ex.getMessage());
        }
        Mt5StrategiesConfig def = createDefaultConfig();
        try {
            if (configYamlPath.getParent() != null) {
                Files.createDirectories(configYamlPath.getParent());
            }
            writeYamlAtomic(configYamlPath, def);
        } catch (Exception ex) {
            log.warn("Unable to persist default MT5 config: {}", ex.getMessage());
        }
        return def;
    }

    private void saveConfigLocked() throws IOException {
        normalizeConfig(this.config);
        writeYamlAtomic(configYamlPath, this.config);
    }

    private void writeYamlAtomic(Path path, Mt5StrategiesConfig cfg) throws IOException {
        com.quant.alpharsix.ai.util.JsonYamlMappers.writeYamlAtomic(path, cfg);
    }

    private void loadAuditHistory() {
        if (!Files.exists(auditJsonlPath)) return;
        try (var reader = Files.newBufferedReader(auditJsonlPath, StandardCharsets.UTF_8)) {
            ArrayDeque<String> tail = new ArrayDeque<>(MAX_AUDIT_ENTRIES);
            String raw;
            while ((raw = reader.readLine()) != null) {
                String trimmed = raw.trim();
                if (trimmed.isEmpty()) continue;
                if (tail.size() >= MAX_AUDIT_ENTRIES) {
                    tail.pollFirst();
                }
                tail.addLast(trimmed);
            }
            for (String line : tail) {
                try {
                    AuditEntry e = COMPACT_JSON.readValue(line, AuditEntry.class);
                    auditLog.addFirst(e);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ex) {
            log.debug("Failed to load MT5 audit history: {}", ex.getMessage());
        }
    }

    private void mirrorAccountHotStateQuietly(
            AccountRuntimeState acc,
            String effectiveGlobalMode,
            Map<String, String> effectiveModeNames
    ) {
        if (!hotStateStore.isAvailable() || acc == null || MOCK_ACCOUNT_ID.equals(acc.accountId)) return;
        try {
            long ttlSec = Math.max(60L, config.getHeartbeatTimeoutSec() * 3L);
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
            hotStateStore.hset(accKey, "configVersion", String.valueOf(configVersion.get()), ttl);
            hotStateStore.hset(accKey, "effectiveGlobalMode", effectiveGlobalMode != null ? effectiveGlobalMode : MODE_ON, ttl);
            hotStateStore.hset(accKey, "effectiveModes", COMPACT_JSON.writeValueAsString(effectiveModeNames), ttl);
            hotStateStore.hset(accKey, "reportedActualModes", COMPACT_JSON.writeValueAsString(acc.reportedActualModes), ttl);
            hotStateStore.set(REDIS_POSITIONS_PREFIX + acc.accountId, COMPACT_JSON.writeValueAsString(acc.positions), ttl);
        } catch (Exception ex) {
            log.debug("Failed to mirror MT5 account hot state {} to {}: {}", acc.accountId, hotStateStore.backendName(), ex.getMessage());
        }
    }

    private void loadEquityCurves() {
        Map<String, List<EquityPoint>> loaded = null;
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
            for (Map.Entry<String, List<EquityPoint>> e : loaded.entrySet()) {
                if (MOCK_ACCOUNT_ID.equals(e.getKey())) continue;
                List<EquityPoint> todayPts = new ArrayList<>();
                for (EquityPoint pt : e.getValue()) {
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

    private void saveEquityCurvesQuietly() {
        try {
            Map<String, List<EquityPoint>> toSave = new LinkedHashMap<>();
            for (Map.Entry<String, List<EquityPoint>> e : equityCurvesByAccount.entrySet()) {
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
        } catch (Exception ignored) {
        }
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

    private boolean matchesAccount(StrategyConfig st, String accountId) {
        return st.getAccountId() == null || st.getAccountId().isBlank()
                || st.getAccountId().equalsIgnoreCase(accountId);
    }

    private static Mt5StrategiesConfig createDefaultConfig() {
        Mt5StrategiesConfig cfg = new Mt5StrategiesConfig();
        List<StrategyConfig> list = new ArrayList<>();

        StrategyConfig s1 = new StrategyConfig();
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

        StrategyConfig s2 = new StrategyConfig();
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

        StrategyConfig s3 = new StrategyConfig();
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

    private static void normalizeConfig(Mt5StrategiesConfig cfg) {
        cfg.setGlobalMode(normalizeGlobalMode(cfg.getGlobalMode()));
        if (cfg.getHeartbeatTimeoutSec() < 4) cfg.setHeartbeatTimeoutSec(12);
        if (cfg.getHeartbeatTimeoutSec() > 120) cfg.setHeartbeatTimeoutSec(120);
        if (cfg.getStrategies() == null) cfg.setStrategies(new ArrayList<>());
        for (StrategyConfig st : cfg.getStrategies()) {
            st.setSymbol(normalizeSymbol(st.getSymbol()));
            st.setDesiredMode(normalizeStrategyMode(st.getDesiredMode()));
            st.setAlpharsixTimeframe(normalizeTimeframe(st.getAlpharsixTimeframe()));
            if (st.getAllowedAlpharsixs() == null) {
                st.setAllowedAlpharsixs(new ArrayList<>(List.of("HIGH_VOL_TREND")));
            }
        }
    }

    private static Mt5StrategiesConfig deepCopyConfig(Mt5StrategiesConfig src) {
        try {
            return COMPACT_JSON.readValue(COMPACT_JSON.writeValueAsString(src), Mt5StrategiesConfig.class);
        } catch (Exception ex) {
            return src;
        }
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

    private static String normalizeGlobalMode(Object raw) {
        String s = raw == null ? MODE_ON : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (!VALID_GLOBAL_MODES.contains(s)) {
            throw new IllegalArgumentException("无效全局模式: " + raw + "（允许 ON / PAUSE_NEW / OFF）");
        }
        return s;
    }

    private static String normalizeStrategyMode(Object raw) {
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

    private static String normalizeSymbol(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String normalizeSide(String raw) {
        if (raw == null) return "BUY";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        return ("SELL".equals(u) || "SHORT".equals(u) || "1".equals(u)) ? "SELL" : "BUY";
    }

    private static String normalizeTimeframe(String raw) {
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

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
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

    private static final class AccountRuntimeState {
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
