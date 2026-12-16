package com.quant.alpharsix.indicator.calc;

import com.quant.alpharsix.common.model.TradingSession;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.IndicatorSnapshot;
import com.quant.alpharsix.common.model.VolumeProfileBin;
import com.quant.alpharsix.common.model.VolumeProfileSnapshot;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Strictly causal streaming technical indicator calculator for a single (symbol, timeframe).
 * Computes EMA(9/21/55/200), MACD(12,26,9), Wilder RSI(14), KDJ(9,3,3), BOLL(20,2),
 * session VWAP, Volume Ratio, and rolling VPVR (POC / VAH / VAL + price bins).
 */
public final class TimeframeIndicatorTracker {
    private final TradingSession session;

    private final String symbol;
    private final Timeframe timeframe;
    private final double priceEpsilon;
    private final IndicatorConfig cfg;
    private final String volumeSourceLabel;

    private long barCount = 0L;
    private double prevClose = Double.NaN;

    // EMAs
    private double emaFast = Double.NaN;
    private double emaMid = Double.NaN;
    private double emaSlow = Double.NaN;
    private double emaTrend = Double.NaN;

    // MACD
    private double macdEmaFast = Double.NaN;
    private double macdEmaSlow = Double.NaN;
    private double macdSignal = Double.NaN;

    // Wilder RSI
    private double rsiAvgGain = 0.0;
    private double rsiAvgLoss = 0.0;
    private double rsiWarmGainSum = 0.0;
    private double rsiWarmLossSum = 0.0;
    private int rsiDeltaCount = 0;
    private double latestRsi = 50.0;

    // KDJ
    private final double[] kdjHighs;
    private final double[] kdjLows;
    private int kdjHead = 0;
    private int kdjSize = 0;
    private double kdjK = 50.0;
    private double kdjD = 50.0;
    private double kdjJ = 50.0;

    // Bollinger Bands
    private final double[] bollCloses;
    private int bollHead = 0;
    private int bollSize = 0;

    // Volume SMA(20)
    private final double[] volBuf = new double[20];
    private int volHead = 0;
    private int volSize = 0;
    private double volSum = 0.0;

    // Session VWAP (versioned session boundary)
    private long currentVwapDay = Long.MIN_VALUE;
    private double vwapPvSum = 0.0;
    private double vwapVolSum = 0.0;

    // Rolling VPVR ring buffer
    private final int vpCap;
    private final double[] vpOpen;
    private final double[] vpHigh;
    private final double[] vpLow;
    private final double[] vpClose;
    private final double[] vpVol;
    private final double[] vpBuyVolScratch;
    private final double[] vpSellVolScratch;
    private int vpHead = 0;
    private int vpSize = 0;

    private IndicatorSnapshot prevSnapshot;
    private IndicatorSnapshot latestSnapshot;
    private VolumeProfileSnapshot latestVolumeProfile;

    public TimeframeIndicatorTracker(
            String symbol,
            Timeframe timeframe,
            double priceEpsilon,
            IndicatorConfig cfg,
            boolean hasRealExchangeVolume
    ) {
        this(symbol, timeframe, priceEpsilon, cfg, hasRealExchangeVolume, TradingSession.LEGACY_INDICATOR_V1);
    }

    public TimeframeIndicatorTracker(String symbol,
            Timeframe timeframe,
            double priceEpsilon,
            IndicatorConfig cfg,
            boolean hasRealExchangeVolume, TradingSession session) {
        this.session = session;
        this.symbol = symbol;
        this.timeframe = timeframe;
        this.priceEpsilon = Math.max(priceEpsilon, 1e-9);
        this.cfg = cfg;
        this.volumeSourceLabel = hasRealExchangeVolume ? "EXCHANGE_VOL" : "TICK_PROXY_VOL";
        this.kdjHighs = new double[cfg.getKdj().getPeriod()];
        this.kdjLows = new double[cfg.getKdj().getPeriod()];
        this.bollCloses = new double[cfg.getBoll().getPeriod()];
        this.vpCap = cfg.getVolumeProfile().getLookbackBars();
        this.vpOpen = new double[vpCap];
        this.vpHigh = new double[vpCap];
        this.vpLow = new double[vpCap];
        this.vpClose = new double[vpCap];
        this.vpVol = new double[vpCap];
        int vpBins = Math.max(1, cfg.getVolumeProfile().getBinCount());
        this.vpBuyVolScratch = new double[vpBins];
        this.vpSellVolScratch = new double[vpBins];
    }

    public IndicatorSnapshot onClosedBar(Bar bar) {
        double o = bar.open();
        double h = bar.high();
        double l = bar.low();
        double c = bar.close();
        double vol = effectiveVolume(bar);
        long closeMs = bar.closeTimeUtcMs();

        barCount++;

        // 1. EMAs
        emaFast = updateEma(emaFast, c, cfg.getEma().getFastPeriod());
        emaMid = updateEma(emaMid, c, cfg.getEma().getMidPeriod());
        emaSlow = updateEma(emaSlow, c, cfg.getEma().getSlowPeriod());
        emaTrend = updateEma(emaTrend, c, cfg.getEma().getTrendPeriod());

        String emaAlign;
        if (emaFast > emaMid && emaMid > emaSlow) {
            emaAlign = "BULL_ALIGNED";
        } else if (emaFast < emaMid && emaMid < emaSlow) {
            emaAlign = "BEAR_ALIGNED";
        } else {
            emaAlign = "MIXED";
        }

        // 2. MACD
        macdEmaFast = updateEma(macdEmaFast, c, cfg.getMacd().getFastPeriod());
        macdEmaSlow = updateEma(macdEmaSlow, c, cfg.getMacd().getSlowPeriod());
        double macdLine = macdEmaFast - macdEmaSlow;
        macdSignal = updateEma(macdSignal, macdLine, cfg.getMacd().getSignalPeriod());
        double macdHist = macdLine - macdSignal;

        // 3. Wilder RSI
        if (!Double.isNaN(prevClose)) {
            double delta = c - prevClose;
            double gain = Math.max(0.0, delta);
            double loss = Math.max(0.0, -delta);
            int rsiP = cfg.getRsi().getPeriod();
            rsiDeltaCount++;
            if (rsiDeltaCount < rsiP) {
                rsiWarmGainSum += gain;
                rsiWarmLossSum += loss;
                latestRsi = computeRsi(rsiWarmGainSum / rsiDeltaCount, rsiWarmLossSum / rsiDeltaCount);
            } else if (rsiDeltaCount == rsiP) {
                rsiWarmGainSum += gain;
                rsiWarmLossSum += loss;
                rsiAvgGain = rsiWarmGainSum / rsiP;
                rsiAvgLoss = rsiWarmLossSum / rsiP;
                latestRsi = computeRsi(rsiAvgGain, rsiAvgLoss);
            } else {
                rsiAvgGain = (rsiAvgGain * (rsiP - 1) + gain) / rsiP;
                rsiAvgLoss = (rsiAvgLoss * (rsiP - 1) + loss) / rsiP;
                latestRsi = computeRsi(rsiAvgGain, rsiAvgLoss);
            }
        }
        prevClose = c;

        // 4. KDJ
        kdjHighs[kdjHead] = h;
        kdjLows[kdjHead] = l;
        kdjHead = (kdjHead + 1) % kdjHighs.length;
        if (kdjSize < kdjHighs.length) kdjSize++;
        double hh = -Double.MAX_VALUE;
        double ll = Double.MAX_VALUE;
        for (int i = 0; i < kdjSize; i++) {
            if (kdjHighs[i] > hh) hh = kdjHighs[i];
            if (kdjLows[i] < ll) ll = kdjLows[i];
        }
        double rsv = (hh - ll) <= priceEpsilon ? 50.0 : ((c - ll) / (hh - ll)) * 100.0;
        double kAlpha = 1.0 / cfg.getKdj().getKSmooth();
        double dAlpha = 1.0 / cfg.getKdj().getDSmooth();
        kdjK = (1.0 - kAlpha) * kdjK + kAlpha * rsv;
        kdjD = (1.0 - dAlpha) * kdjD + dAlpha * kdjK;
        kdjJ = 3.0 * kdjK - 2.0 * kdjD;

        // 5. Bollinger Bands
        bollCloses[bollHead] = c;
        bollHead = (bollHead + 1) % bollCloses.length;
        if (bollSize < bollCloses.length) bollSize++;
        double bMean = 0.0;
        for (int i = 0; i < bollSize; i++) bMean += bollCloses[i];
        bMean /= bollSize;
        double var = 0.0;
        for (int i = 0; i < bollSize; i++) {
            double diff = bollCloses[i] - bMean;
            var += diff * diff;
        }
        double std = Math.sqrt(var / bollSize);
        double mult = cfg.getBoll().getStdDevMultiplier();
        double bollUpper = bMean + mult * std;
        double bollLower = bMean - mult * std;
        double bollWidthPct = bMean > priceEpsilon ? ((bollUpper - bollLower) / bMean) * 100.0 : 0.0;
        boolean bollSqueeze = isBollSqueeze(bollWidthPct);

        // 6. Volume Ratio (vs SMA20)
        if (volSize == volBuf.length) {
            volSum -= volBuf[volHead];
        } else {
            volSize++;
        }
        volBuf[volHead] = vol;
        volSum += vol;
        volHead = (volHead + 1) % volBuf.length;
        double volAvg = volSum / Math.max(1, volSize);
        double volRatio = volAvg > 1e-9 ? vol / volAvg : 1.0;

        // 7. Session VWAP (versioned session boundary)
        long vwapDay = session.barDay(closeMs);
        if (vwapDay != currentVwapDay) {
            currentVwapDay = vwapDay;
            vwapPvSum = 0.0;
            vwapVolSum = 0.0;
        }
        double typical = (h + l + c) / 3.0;
        vwapPvSum += typical * vol;
        vwapVolSum += vol;
        double vwap = vwapVolSum > 1e-9 ? vwapPvSum / vwapVolSum : c;

        // 8. Rolling VPVR (Volume Profile)
        vpOpen[vpHead] = o;
        vpHigh[vpHead] = h;
        vpLow[vpHead] = l;
        vpClose[vpHead] = c;
        vpVol[vpHead] = vol;
        vpHead = (vpHead + 1) % vpCap;
        if (vpSize < vpCap) vpSize++;

        VolumeProfileSnapshot vpSnap = computeVolumeProfile();
        this.latestVolumeProfile = vpSnap;

        boolean warmedUp = barCount >= Math.max(cfg.getBoll().getPeriod(), cfg.getRsi().getPeriod() + 1);

        this.prevSnapshot = this.latestSnapshot;
        this.latestSnapshot = new IndicatorSnapshot(
                symbol,
                timeframe,
                closeMs,
                c,
                vol,
                volRatio,
                emaFast,
                emaMid,
                emaSlow,
                emaTrend,
                emaAlign,
                macdLine,
                macdSignal,
                macdHist,
                latestRsi,
                kdjK,
                kdjD,
                kdjJ,
                bollUpper,
                bMean,
                bollLower,
                bollWidthPct,
                bollSqueeze,
                vwap,
                vpSnap.pocPrice(),
                vpSnap.vahPrice(),
                vpSnap.valPrice(),
                warmedUp
        );
        return this.latestSnapshot;
    }

    private VolumeProfileSnapshot computeVolumeProfile() {
        if (vpSize == 0) {
            return new VolumeProfileSnapshot(Double.NaN, Double.NaN, Double.NaN, 0.0, volumeSourceLabel, List.of());
        }
        double minP = Double.MAX_VALUE;
        double maxP = -Double.MAX_VALUE;
        for (int i = 0; i < vpSize; i++) {
            if (vpLow[i] < minP) minP = vpLow[i];
            if (vpHigh[i] > maxP) maxP = vpHigh[i];
        }
        if ((maxP - minP) <= priceEpsilon) {
            double mid = (minP + maxP) * 0.5;
            double tot = 0.0;
            for (int i = 0; i < vpSize; i++) tot += vpVol[i];
            VolumeProfileBin single = new VolumeProfileBin(minP, maxP, mid, tot, tot * 0.5, tot * 0.5);
            return new VolumeProfileSnapshot(mid, maxP, minP, tot, volumeSourceLabel, List.of(single));
        }

        int bins = cfg.getVolumeProfile().getBinCount();
        double step = (maxP - minP) / bins;
        double[] buyVol = vpBuyVolScratch.length == bins ? vpBuyVolScratch : new double[bins];
        double[] sellVol = vpSellVolScratch.length == bins ? vpSellVolScratch : new double[bins];
        Arrays.fill(buyVol, 0.0);
        Arrays.fill(sellVol, 0.0);
        double totalVol = 0.0;

        for (int i = 0; i < vpSize; i++) {
            double lo = vpLow[i];
            double hi = vpHigh[i];
            double v = vpVol[i];
            totalVol += v;
            int bStart = Math.max(0, Math.min(bins - 1, (int) ((lo - minP) / step)));
            int bEnd = Math.max(bStart, Math.min(bins - 1, (int) ((hi - minP) / step)));
            int span = bEnd - bStart + 1;
            double perBin = v / span;
            boolean upBar = vpClose[i] >= vpOpen[i];
            // Allocate 65/35 directional split based on bar close vs open (standard proxy VPVR split)
            double buyShare = upBar ? 0.65 : 0.35;
            for (int b = bStart; b <= bEnd; b++) {
                buyVol[b] += perBin * buyShare;
                sellVol[b] += perBin * (1.0 - buyShare);
            }
        }

        int pocIdx = 0;
        double maxBinVol = -1.0;
        List<VolumeProfileBin> binList = new ArrayList<>(bins);
        for (int b = 0; b < bins; b++) {
            double bLo = minP + b * step;
            double bHi = bLo + step;
            double bMid = (bLo + bHi) * 0.5;
            double tot = buyVol[b] + sellVol[b];
            if (tot > maxBinVol) {
                maxBinVol = tot;
                pocIdx = b;
            }
            binList.add(new VolumeProfileBin(bLo, bHi, bMid, tot, buyVol[b], sellVol[b]));
        }

        // Expand outward from POC to capture Value Area (default 70% of total volume)
        double targetVa = totalVol * cfg.getVolumeProfile().getValueAreaRatio();
        double acc = binList.get(pocIdx).totalVolume();
        int loIdx = pocIdx;
        int hiIdx = pocIdx;
        while (acc < targetVa && (loIdx > 0 || hiIdx < bins - 1)) {
            double leftVol = loIdx > 0 ? binList.get(loIdx - 1).totalVolume() : -1.0;
            double rightVol = hiIdx < bins - 1 ? binList.get(hiIdx + 1).totalVolume() : -1.0;
            if (rightVol >= leftVol && hiIdx < bins - 1) {
                hiIdx++;
                acc += binList.get(hiIdx).totalVolume();
            } else if (loIdx > 0) {
                loIdx--;
                acc += binList.get(loIdx).totalVolume();
            } else {
                break;
            }
        }

        return new VolumeProfileSnapshot(
                binList.get(pocIdx).priceMid(),
                binList.get(hiIdx).priceHigh(),
                binList.get(loIdx).priceLow(),
                totalVol,
                volumeSourceLabel,
                binList
        );
    }

    private final double[] widths = new double[100];
    private int widthHead, widthCount;
    private final double[] ranges = new double[20], rangeScratch = new double[20];
    private int rangeHead, rangeCount;

    private boolean isBollSqueeze(double width) {
        if (bollSize < bollCloses.length || !Double.isFinite(width)) return false;
        if (!cfg.getBoll().isRelativeSqueeze()) return width <= cfg.getBoll().getSqueezeWidthPct();
        int below = 0, equal = 0;
        for (int i = 0; i < widthCount; i++) {
            if (widths[i] < width) below++;
            else if (widths[i] == width) equal++;
        }
        boolean squeeze = widthCount == widths.length
                && (below + 0.5 * equal) / widthCount <= cfg.getBoll().getSqueezePercentile();
        widths[widthHead] = width;
        widthHead = (widthHead + 1) % widths.length;
        widthCount = Math.min(widthCount + 1, widths.length);
        return squeeze;
    }

    private double relativeRange(double range) {
        double median = range;
        if (rangeCount > 0) {
            System.arraycopy(ranges, 0, rangeScratch, 0, rangeCount);
            java.util.Arrays.sort(rangeScratch, 0, rangeCount);
            median = (rangeScratch[rangeCount / 2] + rangeScratch[(rangeCount - 1) / 2]) / 2.0;
        }
        ranges[rangeHead] = range;
        rangeHead = (rangeHead + 1) % ranges.length;
        rangeCount = Math.min(rangeCount + 1, ranges.length);
        return range / Math.max(median, priceEpsilon);
    }

    private double effectiveVolume(Bar bar) {
        double relativeRange = relativeRange(bar.range());
        if (bar.tickCount() > 0) {
            // Combine tick volume with normalized range energy so constant-tick synthetic/1m streams still differentiate active bars
            double rangeUnits = Math.max(0.5, relativeRange);
            return bar.tickCount() * (0.6 + 0.4 * Math.min(10.0, rangeUnits));
        }
        return Math.max(1.0, relativeRange);
    }

    private static double updateEma(double prev, double val, int period) {
        if (Double.isNaN(prev)) {
            return val;
        }
        double alpha = 2.0 / (period + 1.0);
        return alpha * val + (1.0 - alpha) * prev;
    }

    private static double computeRsi(double avgGain, double avgLoss) {
        if (avgLoss <= 1e-12) {
            return avgGain <= 1e-12 ? 50.0 : 100.0;
        }
        double rs = avgGain / avgLoss;
        return 100.0 - (100.0 / (1.0 + rs));
    }

    public IndicatorSnapshot prevSnapshot() { return prevSnapshot; }
    public IndicatorSnapshot latestSnapshot() { return latestSnapshot; }
    public VolumeProfileSnapshot latestVolumeProfile() { return latestVolumeProfile; }
    public long barCount() { return barCount; }
}
