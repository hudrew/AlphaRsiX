package com.quant.alpharsix.indicator.calc;

import com.quant.alpharsix.common.model.TradingSession;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.KeyLevelItem;
import com.quant.alpharsix.common.model.KeyLevelZone;
import com.quant.alpharsix.common.model.KeyLevelsSnapshot;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Strictly causal Key Levels Matrix & Liquidity Sweep Zone calculator (pure Java 25).
 * Combines:
 *  - Prior Day / Current Day / Prior Week High-Low (NY Close UTC 22:00 rollover)
 *  - Classic Pivot (P/R1/R2/S1/S2) & Camarilla (H3/L3)
 *  - Current Asia/London/NY session High-Low
 *  - Instrument-generic Psychological Round Numbers derived solely from InstrumentSpec.pipSize
 *  - Local Swing Equal-Highs (EQH) / Equal-Lows (EQL) Liquidity Sweep Zones
 *  - VPVR (POC/VAH/VAL) & Session VWAP
 * Clusters nearby levels within max(clusterAtrFraction * ATR, 2 * pipSize) into scored confluence zones.
 */
public final class KeyLevelCalculator {
    private final TradingSession session;
    private static final int ATR_WIN = 20;

    private final InstrumentSpec spec;
    private final Timeframe timeframe;
    private final IndicatorConfig.KeyLevelsConfig cfg;
    private final double priceEpsilon;

    // NY-close day tracking
    private long currDayIdx = Long.MIN_VALUE;
    private double currDayHigh = Double.NaN;
    private double currDayLow = Double.NaN;
    private double currDayClose = Double.NaN;
    private double prevDayHigh = Double.NaN;
    private double prevDayLow = Double.NaN;
    private double prevDayClose = Double.NaN;

    // Week tracking
    private long currWeekIdx = Long.MIN_VALUE;
    private double currWeekHigh = Double.NaN;
    private double currWeekLow = Double.NaN;
    private double prevWeekHigh = Double.NaN;
    private double prevWeekLow = Double.NaN;

    // Intraday session high/low (reset per NY day)
    private double asiaHigh = Double.NaN;
    private double asiaLow = Double.NaN;
    private double londonHigh = Double.NaN;
    private double londonLow = Double.NaN;
    private double nyHigh = Double.NaN;
    private double nyLow = Double.NaN;

    // Rolling TR median buffer (robust ATR estimate, resistant to single spike)
    private final double[] trBuf = new double[ATR_WIN];
    private final double[] trScratch = new double[ATR_WIN];
    private int trHead = 0;
    private int trSize = 0;
    private double prevClose = Double.NaN;

    // Rolling bar high/low ring buffer & zero-boxing scratch arrays for causal swing / EQH / EQL sweep detection
    private final int swingCap;
    private final double[] winHigh;
    private final double[] winLow;
    private final double[] scratchHigh;
    private final double[] scratchLow;
    private final double[] pivotHighBuf;
    private final double[] pivotLowBuf;
    private int winHead = 0;
    private int winSize = 0;

    private KeyLevelsSnapshot latestSnapshot;

    public KeyLevelCalculator(InstrumentSpec spec, Timeframe timeframe, IndicatorConfig.KeyLevelsConfig cfg) {
        this(spec, timeframe, cfg, TradingSession.LEGACY_INDICATOR_V1);
    }

    public KeyLevelCalculator(InstrumentSpec spec, Timeframe timeframe, IndicatorConfig.KeyLevelsConfig cfg, TradingSession session) {
        this.session = session;
        this.spec = spec;
        this.timeframe = timeframe;
        this.cfg = cfg != null ? cfg : new IndicatorConfig.KeyLevelsConfig();
        this.priceEpsilon = Math.max(spec.priceEpsilon(), 1e-9);
        this.swingCap = this.cfg.getSwingLookbackBars();
        this.winHigh = new double[swingCap];
        this.winLow = new double[swingCap];
        this.scratchHigh = new double[swingCap];
        this.scratchLow = new double[swingCap];
        this.pivotHighBuf = new double[swingCap];
        this.pivotLowBuf = new double[swingCap];
    }

    public KeyLevelsSnapshot onClosedBar(Bar bar, IndicatorSnapshot ind) {
        if (!cfg.isEnabled() || bar == null) {
            return latestSnapshot;
        }
        double h = bar.high();
        double l = bar.low();
        double c = bar.close();
        long closeMs = bar.closeTimeUtcMs();

        // 1. Update rolling robust ATR (median TR)
        double tr = bar.trueRange(prevClose);
        trBuf[trHead] = Math.max(tr, priceEpsilon);
        trHead = (trHead + 1) % ATR_WIN;
        if (trSize < ATR_WIN) {
            trSize++;
        }
        prevClose = c;
        double atrEst = medianOfBuffer(trBuf, trSize);

        // 2. Update NY-close day & week ranges (strictly causal: prev day only updated when day rolls)
        long dayIdx = session.barDay(closeMs);
        if (currDayIdx == Long.MIN_VALUE) {
            currDayIdx = dayIdx;
            currDayHigh = h;
            currDayLow = l;
            currDayClose = c;
        } else if (dayIdx > currDayIdx) {
            prevDayHigh = currDayHigh;
            prevDayLow = currDayLow;
            prevDayClose = currDayClose;
            currDayIdx = dayIdx;
            currDayHigh = h;
            currDayLow = l;
            currDayClose = c;
            asiaHigh = asiaLow = londonHigh = londonLow = nyHigh = nyLow = Double.NaN;
        } else {
            currDayHigh = Math.max(currDayHigh, h);
            currDayLow = Math.min(currDayLow, l);
            currDayClose = c;
        }

        // NY day indexes are trading-session open dates: Sunday 17:00 starts Monday trading.
        int weekOffset = session == TradingSession.NY_17_V2 ? 4 : 3;
        long weekIdx = Math.floorDiv(dayIdx + weekOffset, 7);
        if (currWeekIdx == Long.MIN_VALUE) {
            currWeekIdx = weekIdx;
            currWeekHigh = h;
            currWeekLow = l;
        } else if (weekIdx > currWeekIdx) {
            prevWeekHigh = currWeekHigh;
            prevWeekLow = currWeekLow;
            currWeekIdx = weekIdx;
            currWeekHigh = h;
            currWeekLow = l;
        } else {
            currWeekHigh = Math.max(currWeekHigh, h);
            currWeekLow = Math.min(currWeekLow, l);
        }

        // Intraday session extremes (UTC hours: Asia 00-07, London 07-12, NY 12-21)
        int utcHour = (int) Math.floorMod(closeMs / 3_600_000L, 24L);
        if (utcHour < 7) {
            asiaHigh = Double.isNaN(asiaHigh) ? h : Math.max(asiaHigh, h);
            asiaLow = Double.isNaN(asiaLow) ? l : Math.min(asiaLow, l);
        } else if (utcHour < 12) {
            londonHigh = Double.isNaN(londonHigh) ? h : Math.max(londonHigh, h);
            londonLow = Double.isNaN(londonLow) ? l : Math.min(londonLow, l);
        } else if (utcHour < 21) {
            nyHigh = Double.isNaN(nyHigh) ? h : Math.max(nyHigh, h);
            nyLow = Double.isNaN(nyLow) ? l : Math.min(nyLow, l);
        }

        // 3. Push rolling swing window
        winHigh[winHead] = h;
        winLow[winHead] = l;
        winHead = (winHead + 1) % swingCap;
        if (winSize < swingCap) {
            winSize++;
        }

        // 4. Assemble raw key levels & liquidity sweep zones
        double maxDist = Math.max(atrEst * cfg.getMaxDisplayDistanceAtr(), spec.pipSize() * 35.0);
        List<KeyLevelItem> raw = new ArrayList<>();
        List<KeyLevelItem> sweeps = new ArrayList<>();

        double bullBearPivot = c;

        // Prior Day & Classic/Camarilla Pivots
        if (Double.isFinite(prevDayHigh) && Double.isFinite(prevDayLow) && Double.isFinite(prevDayClose)) {
            double pdRange = Math.max(prevDayHigh - prevDayLow, priceEpsilon);
            double pp = (prevDayHigh + prevDayLow + prevDayClose) / 3.0;
            double r1 = 2.0 * pp - prevDayLow;
            double s1 = 2.0 * pp - prevDayHigh;
            double r2 = pp + pdRange;
            double s2 = pp - pdRange;
            double camH3 = prevDayClose + pdRange * (1.1 / 4.0);
            double camL3 = prevDayClose - pdRange * (1.1 / 4.0);
            bullBearPivot = pp;

            addIfNear(raw, "PP", "日内多空分水岭 PP", "PIVOT", pp, "PIVOT_LINE", 30, c, maxDist);
            addIfNear(raw, "R1", "经典枢轴 R1", "PIVOT", r1, roleRel(r1, c), 24, c, maxDist);
            addIfNear(raw, "S1", "经典枢轴 S1", "PIVOT", s1, roleRel(s1, c), 24, c, maxDist);
            addIfNear(raw, "R2", "经典枢轴 R2", "PIVOT", r2, roleRel(r2, c), 18, c, maxDist);
            addIfNear(raw, "S2", "经典枢轴 S2", "PIVOT", s2, roleRel(s2, c), 18, c, maxDist);
            addIfNear(raw, "CAM_H3", "卡玛利拉 H3", "PIVOT", camH3, roleRel(camH3, c), 16, c, maxDist);
            addIfNear(raw, "CAM_L3", "卡玛利拉 L3", "PIVOT", camL3, roleRel(camL3, c), 16, c, maxDist);

            addIfNear(raw, "PDH", "前日高点 PDH", "PRIOR_RANGE", prevDayHigh, roleRel(prevDayHigh, c), 32, c, maxDist);
            addIfNear(raw, "PDL", "前日低点 PDL", "PRIOR_RANGE", prevDayLow, roleRel(prevDayLow, c), 32, c, maxDist);
            addIfNear(sweeps, "SWEEP_PDH", "前日高点上方止损区 (PDH)", "LIQUIDITY_SWEEP", prevDayHigh, "SWEEP_HIGH", 34, c, maxDist);
            addIfNear(sweeps, "SWEEP_PDL", "前日低点下方止损区 (PDL)", "LIQUIDITY_SWEEP", prevDayLow, "SWEEP_LOW", 34, c, maxDist);
        } else if (ind != null && Double.isFinite(ind.vwap()) && ind.vwap() > 0.0) {
            bullBearPivot = ind.vwap();
        }

        // Prior Week High/Low
        if (Double.isFinite(prevWeekHigh) && Double.isFinite(prevWeekLow)) {
            addIfNear(raw, "PWH", "前周高点 PWH", "PRIOR_RANGE", prevWeekHigh, roleRel(prevWeekHigh, c), 34, c, maxDist);
            addIfNear(raw, "PWL", "前周低点 PWL", "PRIOR_RANGE", prevWeekLow, roleRel(prevWeekLow, c), 34, c, maxDist);
        }

        // Session Highs/Lows
        if (Double.isFinite(asiaHigh) && utcHour >= 7) {
            addIfNear(raw, "ASIA_H", "亚盘高点", "SESSION", asiaHigh, roleRel(asiaHigh, c), 18, c, maxDist);
            addIfNear(raw, "ASIA_L", "亚盘低点", "SESSION", asiaLow, roleRel(asiaLow, c), 18, c, maxDist);
        }
        if (Double.isFinite(londonHigh) && utcHour >= 12) {
            addIfNear(raw, "LDN_H", "欧盘高点", "SESSION", londonHigh, roleRel(londonHigh, c), 20, c, maxDist);
            addIfNear(raw, "LDN_L", "欧盘低点", "SESSION", londonLow, roleRel(londonLow, c), 20, c, maxDist);
        }

        if (Double.isFinite(nyHigh)) {
            addIfNear(raw, "NY_H", "纽约盘高点", "SESSION", nyHigh, roleRel(nyHigh, c), 20, c, maxDist);
            addIfNear(raw, "NY_L", "纽约盘低点", "SESSION", nyLow, roleRel(nyLow, c), 20, c, maxDist);
        }

        // VPVR & VWAP from indicator snapshot
        if (ind != null) {
            if (Double.isFinite(ind.vwap()) && ind.vwap() > 0.0) {
                addIfNear(raw, "VWAP", "日内均价 VWAP", "VWAP", ind.vwap(), "PIVOT_LINE", 26, c, maxDist);
                if (!Double.isFinite(prevDayClose)) {
                    bullBearPivot = ind.vwap();
                } else {
                    bullBearPivot = 0.55 * bullBearPivot + 0.45 * ind.vwap();
                }
            }
            if (Double.isFinite(ind.pocPrice()) && ind.pocPrice() > 0.0) {
                addIfNear(raw, "VPVR_POC", "筹码控制点 POC", "VPVR", ind.pocPrice(), roleRel(ind.pocPrice(), c), 30, c, maxDist);
            }
            if (Double.isFinite(ind.vahPrice()) && ind.vahPrice() > 0.0) {
                addIfNear(raw, "VPVR_VAH", "价值区上沿 VAH", "VPVR", ind.vahPrice(), roleRel(ind.vahPrice(), c), 20, c, maxDist);
            }
            if (Double.isFinite(ind.valPrice()) && ind.valPrice() > 0.0) {
                addIfNear(raw, "VPVR_VAL", "价值区下沿 VAL", "VPVR", ind.valPrice(), roleRel(ind.valPrice(), c), 20, c, maxDist);
            }
        }

        // Psychological Round Numbers derived purely from InstrumentSpec.pipSize
        addPsychologicalRoundLevels(raw, c, maxDist);

        // Structural Equal Highs (EQH) / Equal Lows (EQL) Liquidity Sweep detection
        detectEqualSwingSweeps(raw, sweeps, c, atrEst, maxDist);

        // 5. Cluster nearby levels into Confluence Zones
        double clusterTol = Math.max(atrEst * cfg.getClusterAtrFraction(), spec.pipSize() * 2.0);
        List<KeyLevelZone> zones = clusterIntoZones(raw, sweeps, c, clusterTol);

        raw.sort(Comparator.comparingDouble(KeyLevelItem::price).reversed());
        sweeps.sort(Comparator.comparingDouble(KeyLevelItem::price).reversed());

        this.latestSnapshot = new KeyLevelsSnapshot(
                spec.symbol(),
                timeframe,
                closeMs,
                c,
                bullBearPivot,
                atrEst,
                List.copyOf(raw),
                List.copyOf(zones),
                List.copyOf(sweeps)
        );
        return this.latestSnapshot;
    }

    public KeyLevelsSnapshot latestSnapshot() {
        return latestSnapshot;
    }

    private void addPsychologicalRoundLevels(List<KeyLevelItem> raw, double refPrice, double maxDist) {
        double majorStep = spec.pipSize() * 100.0; // XAUUSD: 10.0, EURUSD: 0.0100, USDJPY: 1.00
        double halfStep = spec.pipSize() * 50.0;   // XAUUSD: 5.0,  EURUSD: 0.0050, USDJPY: 0.50
        if (majorStep <= 0.0 || !Double.isFinite(refPrice) || refPrice <= 0.0) {
            return;
        }
        long baseMajor = Math.round(Math.floor(refPrice / majorStep));
        for (int k = -2; k <= 3; k++) {
            double lvl = (baseMajor + k) * majorStep;
            if (lvl > 0.0) {
                addIfNear(raw, "ROUND_MAJOR", "整数心理大关", "ROUND_NUMBER", lvl, roleRel(lvl, refPrice), 22, refPrice, maxDist);
            }
        }
        long baseHalf = Math.round(Math.floor(refPrice / halfStep));
        for (int k = -1; k <= 2; k++) {
            double lvl = (baseHalf + k) * halfStep;
            boolean isMajor = Math.abs(Math.IEEEremainder(lvl, majorStep)) < priceEpsilon * 2.0;
            if (!isMajor && lvl > 0.0) {
                addIfNear(raw, "ROUND_HALF", "半整数心理关口", "ROUND_NUMBER", lvl, roleRel(lvl, refPrice), 14, refPrice, maxDist);
            }
        }
    }

    private void detectEqualSwingSweeps(
            List<KeyLevelItem> raw,
            List<KeyLevelItem> sweeps,
            double refPrice,
            double atrEst,
            double maxDist
    ) {
        if (winSize < 9) {
            return;
        }
        // Reconstruct chronological order into pre-allocated primitive scratch buffers (zero boxing)
        int start = (winHead - winSize + swingCap) % swingCap;
        for (int i = 0; i < winSize; i++) {
            int idx = (start + i) % swingCap;
            scratchHigh[i] = winHigh[idx];
            scratchLow[i] = winLow[idx];
        }

        int pivotHighCount = 0;
        int pivotLowCount = 0;
        // Strict causal 2-bar left/right confirmation inside historical window (last index is winSize-3)
        for (int i = 2; i <= winSize - 3; i++) {
            double hi = scratchHigh[i];
            if (hi >= scratchHigh[i - 1] && hi >= scratchHigh[i - 2] && hi > scratchHigh[i + 1] && hi >= scratchHigh[i + 2]) {
                pivotHighBuf[pivotHighCount++] = hi;
            }
            double lo = scratchLow[i];
            if (lo <= scratchLow[i - 1] && lo <= scratchLow[i - 2] && lo < scratchLow[i + 1] && lo <= scratchLow[i + 2]) {
                pivotLowBuf[pivotLowCount++] = lo;
            }
        }

        double sweepTol = Math.max(atrEst * cfg.getSweepToleranceAtrFraction(), spec.pipSize() * 1.5);
        double eqh = findBestEqualCluster(pivotHighBuf, pivotHighCount, sweepTol, true);
        if (Double.isFinite(eqh)) {
            addIfNear(sweeps, "SWEEP_EQH", "等高点空头止损聚集区 (EQH)", "LIQUIDITY_SWEEP", eqh, "SWEEP_HIGH", 35, refPrice, maxDist);
            addIfNear(raw, "EQH", "等高点扫损区 EQH", "LIQUIDITY_SWEEP", eqh, roleRel(eqh, refPrice), 28, refPrice, maxDist);
        }
        double eql = findBestEqualCluster(pivotLowBuf, pivotLowCount, sweepTol, false);
        if (Double.isFinite(eql)) {
            addIfNear(sweeps, "SWEEP_EQL", "等低点多头止损聚集区 (EQL)", "LIQUIDITY_SWEEP", eql, "SWEEP_LOW", 35, refPrice, maxDist);
            addIfNear(raw, "EQL", "等低点扫损区 EQL", "LIQUIDITY_SWEEP", eql, roleRel(eql, refPrice), 28, refPrice, maxDist);
        }
    }

    private static double findBestEqualCluster(double[] pivots, int count, double tol, boolean pickHighest) {
        if (count < 2) {
            return Double.NaN;
        }
        double bestPrice = Double.NaN;
        int bestCount = 1;
        for (int i = 0; i < count; i++) {
            double p = pivots[i];
            int cnt = 0;
            double sum = 0.0;
            for (int j = 0; j < count; j++) {
                double q = pivots[j];
                if (Math.abs(q - p) <= tol) {
                    cnt++;
                    sum += q;
                }
            }
            if (cnt >= 2) {
                double avg = sum / cnt;
                boolean better = cnt > bestCount
                        || (cnt == bestCount && (Double.isNaN(bestPrice)
                        || (pickHighest ? avg > bestPrice : avg < bestPrice)));
                if (better) {
                    bestCount = cnt;
                    bestPrice = avg;
                }
            }
        }
        return bestPrice;
    }

    private List<KeyLevelZone> clusterIntoZones(
            List<KeyLevelItem> raw,
            List<KeyLevelItem> sweeps,
            double refPrice,
            double clusterTol
    ) {
        if (raw.isEmpty()) {
            return List.of();
        }
        List<KeyLevelItem> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparingDouble(KeyLevelItem::price));

        List<List<KeyLevelItem>> groups = new ArrayList<>();
        List<KeyLevelItem> current = new ArrayList<>();
        for (KeyLevelItem item : sorted) {
            if (current.isEmpty()) {
                current.add(item);
            } else {
                double anchor = current.get(0).price();
                double prev = current.get(current.size() - 1).price();
                if ((item.price() - prev) <= clusterTol && (item.price() - anchor) <= clusterTol * 1.8) {
                    current.add(item);
                } else {
                    groups.add(current);
                    current = new ArrayList<>();
                    current.add(item);
                }
            }
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }

        List<KeyLevelZone> zones = new ArrayList<>();
        for (List<KeyLevelItem> g : groups) {
            double lo = g.get(0).price();
            double hi = g.get(g.size() - 1).price();
            double wSum = 0.0;
            double wpSum = 0.0;
            int totalWeight = 0;
            boolean hasSweep = false;
            Set<String> factorCodes = new LinkedHashSet<>();
            for (KeyLevelItem it : g) {
                int w = Math.max(1, it.weight());
                wSum += w;
                wpSum += it.price() * w;
                totalWeight += w;
                factorCodes.add(it.code());
                if ("LIQUIDITY_SWEEP".equals(it.category()) || "PDH".equals(it.code()) || "PDL".equals(it.code())) {
                    hasSweep = true;
                }
            }
            double center = wSum > 0.0 ? wpSum / wSum : (lo + hi) * 0.5;
            if (!hasSweep) {
                for (KeyLevelItem sw : sweeps) {
                    if (Math.abs(sw.price() - center) <= clusterTol * 1.2) {
                        hasSweep = true;
                        break;
                    }
                }
            }

            // Require either multi-factor confluence (>=2 factors) or high single-factor weight (>=28)
            if (factorCodes.size() < 2 && totalWeight < 28) {
                continue;
            }
            int strength = Math.min(100, totalWeight + (factorCodes.size() - 1) * 14 + (hasSweep ? 10 : 0));
            String role;
            if (Math.abs(center - refPrice) <= clusterTol * 0.65) {
                role = "PIVOT_BAND";
            } else {
                role = center > refPrice ? "RESISTANCE" : "SUPPORT";
            }
            double pad = Math.max(clusterTol * 0.25, spec.pipSize() * 0.5);
            double bandLo = Math.min(lo, center - pad);
            double bandHi = Math.max(hi, center + pad);
            String summary = (role.equals("RESISTANCE") ? "共振阻力" : role.equals("SUPPORT") ? "共振支撑" : "多空争夺带")
                    + " (" + String.join("+", factorCodes) + ")"
                    + (hasSweep ? " · 含扫损区" : "");
            zones.add(new KeyLevelZone(
                    bandLo, bandHi, center, role, strength, hasSweep, summary, List.copyOf(factorCodes)
            ));
        }

        // Keep top 8 highest-strength zones sorted from highest price to lowest price
        zones.sort(Comparator.comparingInt(KeyLevelZone::strength).reversed());
        if (zones.size() > 8) {
            zones = new ArrayList<>(zones.subList(0, 8));
        }
        zones.sort(Comparator.comparingDouble(KeyLevelZone::centerPrice).reversed());
        return zones;
    }

    private void addIfNear(
            List<KeyLevelItem> list,
            String code,
            String label,
            String category,
            double price,
            String role,
            int weight,
            double refPrice,
            double maxDist
    ) {
        if (!Double.isFinite(price) || price <= 0.0) {
            return;
        }
        if (Math.abs(price - refPrice) <= maxDist) {
            list.add(new KeyLevelItem(code, label, category, price, role, weight));
        }
    }

    private static String roleRel(double price, double refPrice) {
        return price >= refPrice ? "RESISTANCE" : "SUPPORT";
    }

    private double medianOfBuffer(double[] buf, int size) {
        if (size <= 0) {
            return 1e-6;
        }
        System.arraycopy(buf, 0, trScratch, 0, size);
        Arrays.sort(trScratch, 0, size);
        int mid = size / 2;
        return (size % 2 == 1) ? trScratch[mid] : 0.5 * (trScratch[mid - 1] + trScratch[mid]);
    }
}
