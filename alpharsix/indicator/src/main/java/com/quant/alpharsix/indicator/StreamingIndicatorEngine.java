package com.quant.alpharsix.indicator;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.model.TradingSession;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.KeyLevelsSnapshot;
import com.quant.alpharsix.common.model.OrderFlowBarSnapshot;
import com.quant.alpharsix.common.model.VolumeProfileSnapshot;
import com.quant.alpharsix.common.spi.AlertNotifier;
import com.quant.alpharsix.indicator.alert.AlertRuleEvaluator;
import com.quant.alpharsix.indicator.calc.KeyLevelCalculator;
import com.quant.alpharsix.indicator.calc.OrderFlowTracker;
import com.quant.alpharsix.indicator.calc.TimeframeIndicatorTracker;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Pure Java 25 multi-timeframe streaming technical indicator & real-time alert engine for a single instrument.
 * Tracks all 8 public timeframes (MICRO/M1, M5, M10, M15, M30, H1, H4, D1) strictly causally.
 */
public final class StreamingIndicatorEngine {
    private final InstrumentSpec spec;
    private final IndicatorConfig config;
    private final Map<Timeframe, TimeframeIndicatorTracker> trackers = new EnumMap<>(Timeframe.class);
    private final Map<Timeframe, KeyLevelCalculator> keyLevelCalculators = new EnumMap<>(Timeframe.class);
    private final Map<Timeframe, OrderFlowTracker> orderFlowTrackers = new EnumMap<>(Timeframe.class);
    private final AlertRuleEvaluator alertEvaluator;
    private final List<AlertNotifier> notifiers;
    private final Deque<AlertSignal> emittedAlerts = new ArrayDeque<>();
    private final int maxStoredAlerts;
    private boolean liveBarSeen = false;
    private long maxSeededCloseUtcMs = Long.MIN_VALUE;

    public StreamingIndicatorEngine(InstrumentSpec spec, IndicatorConfig config) {
        this(spec, config, List.of());
    }

    public StreamingIndicatorEngine(InstrumentSpec spec, IndicatorConfig config, List<AlertNotifier> notifiers) {
        this(spec, config, notifiers, TradingSession.LEGACY_INDICATOR_V1);
    }

    public StreamingIndicatorEngine(InstrumentSpec spec, IndicatorConfig config, List<AlertNotifier> notifiers, TradingSession session) {
        this.spec = spec;
        this.config = config != null ? config : IndicatorConfig.defaults();
        this.alertEvaluator = new AlertRuleEvaluator(this.config);
        this.notifiers = notifiers != null ? List.copyOf(notifiers) : List.of();
        this.maxStoredAlerts = this.config.getOrderFlow().getMaxStoredAlerts();
        boolean hasExchangeVol = spec.assetClass() == AssetClass.METAL;
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            trackers.put(tf, new TimeframeIndicatorTracker(
                    spec.symbol(), tf, spec.priceEpsilon(), this.config, hasExchangeVol, session
            ));
            keyLevelCalculators.put(tf, new KeyLevelCalculator(spec, tf, this.config.getKeyLevels(), session));
            orderFlowTrackers.put(tf, new OrderFlowTracker(
                    spec.symbol(), tf, spec.priceEpsilon(), hasExchangeVol, this.config.getOrderFlow(), session
            ));
        }
    }

    /**
     * Seed historical warmup bar (updates indicator state without emitting historical alerts).
     * Enforces strict causal ordering: only closed bars seeded before any live bar arrives.
     */
    public void seedHistoricalBar(Bar bar) {
        if (bar == null) {
            return;
        }
        if (!bar.closed()) {
            throw new IllegalArgumentException("Historical warmup bar must be closed: " + bar);
        }
        if (liveBarSeen) {
            throw new IllegalStateException("Cannot seed historical warmup bar after live bars have been processed");
        }
        if (bar.closeTimeUtcMs() > maxSeededCloseUtcMs) {
            maxSeededCloseUtcMs = bar.closeTimeUtcMs();
        }
        Timeframe publicTf = toPublicTimeframe(bar.timeframe());
        TimeframeIndicatorTracker tracker = trackers.get(publicTf);
        if (tracker != null) {
            IndicatorSnapshot snap = tracker.onClosedBar(bar);
            KeyLevelCalculator kl = keyLevelCalculators.get(publicTf);
            if (kl != null) {
                kl.onClosedBar(bar, snap);
            }
            OrderFlowTracker of = orderFlowTrackers.get(publicTf);
            if (of != null) {
                of.onClosedBar(bar);
            }
        }
    }

    /**
     * Strictly causal update on every closed bar; evaluates alert rules against the concurrent MarketAlpharsix context.
     */
    public IndicatorSnapshot onClosedBar(Bar bar, MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir) {
        return onClosedBar(bar, alpharsixContext, alpharsixDir, false);
    }

    /** The execution guard mutes alerts without changing the bar regime or indicator updates. */
    public IndicatorSnapshot onClosedBar(Bar bar, MarketAlpharsix alpharsixContext, MarketDirection alpharsixDir,
                                         boolean executionHaltActive) {
        if (!liveBarSeen) {
            if (maxSeededCloseUtcMs != Long.MIN_VALUE && bar.closeTimeUtcMs() < maxSeededCloseUtcMs) {
                throw new IllegalArgumentException("Causal violation: seeded historical bar closeTimeUtcMs ("
                        + maxSeededCloseUtcMs + ") exceeds first live bar closeTimeUtcMs (" + bar.closeTimeUtcMs() + ")");
            }
            liveBarSeen = true;
        }
        Timeframe publicTf = toPublicTimeframe(bar.timeframe());
        TimeframeIndicatorTracker tracker = trackers.get(publicTf);
        if (tracker == null) {
            return null;
        }
        IndicatorSnapshot curr = tracker.onClosedBar(bar);
        IndicatorSnapshot prev = tracker.prevSnapshot();
        KeyLevelCalculator kl = keyLevelCalculators.get(publicTf);
        // Strictly causal: capture key levels known BEFORE this bar closed for breakout & liquidity sweep evaluation
        KeyLevelsSnapshot prevKl = kl != null ? kl.latestSnapshot() : null;
        if (kl != null) {
            kl.onClosedBar(bar, curr);
        }
        OrderFlowTracker of = orderFlowTrackers.get(publicTf);
        OrderFlowBarSnapshot ofSnap = of != null ? of.onClosedBar(bar) : null;

        List<AlertSignal> alerts = alertEvaluator.evaluate(prev, curr, bar, prevKl, ofSnap, alpharsixContext, alpharsixDir, executionHaltActive);
        if (!alerts.isEmpty()) {
            for (AlertSignal sig : alerts) {
                if (emittedAlerts.size() >= maxStoredAlerts) {
                    emittedAlerts.pollFirst();
                }
                emittedAlerts.addLast(sig);
                for (AlertNotifier notifier : notifiers) {
                    try {
                        notifier.notifyAlert(sig);
                    } catch (Exception ignored) {
                        // Notifier failures must never disrupt streaming indicator calculation
                    }
                }
            }
        }
        return curr;
    }

    public IndicatorSnapshot latestSnapshot(Timeframe tf) {
        TimeframeIndicatorTracker t = trackers.get(toPublicTimeframe(tf));
        return t != null ? t.latestSnapshot() : null;
    }

    public VolumeProfileSnapshot latestVolumeProfile(Timeframe tf) {
        TimeframeIndicatorTracker t = trackers.get(toPublicTimeframe(tf));
        return t != null ? t.latestVolumeProfile() : null;
    }

    public KeyLevelsSnapshot latestKeyLevels(Timeframe tf) {
        KeyLevelCalculator kl = keyLevelCalculators.get(toPublicTimeframe(tf));
        return kl != null ? kl.latestSnapshot() : null;
    }

    public OrderFlowBarSnapshot latestOrderFlow(Timeframe tf) {
        OrderFlowTracker of = orderFlowTrackers.get(toPublicTimeframe(tf));
        return of != null ? of.latestSnapshot() : null;
    }

    public Map<Timeframe, KeyLevelsSnapshot> latestAllKeyLevels() {
        Map<Timeframe, KeyLevelsSnapshot> out = new EnumMap<>(Timeframe.class);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            KeyLevelsSnapshot kl = latestKeyLevels(tf);
            if (kl != null) {
                out.put(tf, kl);
            }
        }
        return out;
    }

    public Map<Timeframe, IndicatorSnapshot> latestAllSnapshots() {
        Map<Timeframe, IndicatorSnapshot> out = new EnumMap<>(Timeframe.class);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            IndicatorSnapshot snap = latestSnapshot(tf);
            if (snap != null) {
                out.put(tf, snap);
            }
        }
        return out;
    }

    public Map<Timeframe, VolumeProfileSnapshot> latestAllVolumeProfiles() {
        Map<Timeframe, VolumeProfileSnapshot> out = new EnumMap<>(Timeframe.class);
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            VolumeProfileSnapshot vp = latestVolumeProfile(tf);
            if (vp != null) {
                out.put(tf, vp);
            }
        }
        return out;
    }

    public List<AlertSignal> emittedAlerts() {
        return List.copyOf(emittedAlerts);
    }

    public static Timeframe toPublicTimeframe(Timeframe tf) {
        return tf == Timeframe.M1 ? Timeframe.MICRO : tf;
    }
}
