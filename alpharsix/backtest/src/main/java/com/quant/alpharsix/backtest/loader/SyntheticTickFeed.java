package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.enums.SourceCategory;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.DataQualityStats;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.spi.MarketDataFeed;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Deterministic multi-alpharsix synthetic FX/Metals tick feed (for --demo-synthetic & E2E verification).
 * Generates distinct alternating market episodes:
 * - Quiet Asia LOW_VOL_RANGE
 * - Clean London/NY HIGH_VOL_TREND breakouts (bullish & bearish)
 * - High-amplitude whipsaw HIGH_VOL_CHOP mean-reverting sweeps
 * - Normal momentum drifts
 * - Periodic liquidity/news spread spikes triggering HALT
 */
public final class SyntheticTickFeed implements MarketDataFeed {
    private static final long DEMO_START_UTC_MS = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();

    private final InstrumentSpec spec;
    private final long startUtcMs;
    private final int totalSeconds;
    private final long seed;

    private DataQualityStats stats;

    public SyntheticTickFeed(InstrumentSpec spec, long startUtcMs, int totalSeconds, long seed) {
        this.spec = spec;
        this.startUtcMs = startUtcMs;
        this.totalSeconds = totalSeconds;
        this.seed = seed;
    }

    public static SyntheticTickFeed defaultDemo(InstrumentSpec spec, int tradingHours) {
        long seed = spec.symbol().hashCode() * 31L + 202601L;
        return new SyntheticTickFeed(spec, DEMO_START_UTC_MS, tradingHours * 3600, seed);
    }

    /**
     * Generates strictly causal historical warmup bars (closeTimeUtcMs <= DEMO_START_UTC_MS)
     * so H1/H4/D1 are warmed up from tick 1 during synthetic demo runs.
     */
    public static List<Bar> generateWarmupBars(InstrumentSpec spec) {
        double basePrice = defaultBasePrice(spec.symbol());
        double pip = spec.pipSize();
        Random rnd = new Random(spec.symbol().hashCode() * 17L + 99L);
        List<Bar> bars = new ArrayList<>();
        for (Timeframe tf : List.of(Timeframe.H1, Timeframe.H4, Timeframe.D1)) {
            double scale = switch (tf) {
                case H1 -> 12.0 * pip;
                case H4 -> 26.0 * pip;
                case D1 -> 55.0 * pip;
                default -> 10.0 * pip;
            };
            double p = basePrice - 20.0 * pip;
            for (int i = 25; i >= 1; i--) {
                long closeMs = DEMO_START_UTC_MS - (long) (i - 1) * tf.durationMs();
                long openMs = closeMs - tf.durationMs();
                double open = p;
                double delta = (rnd.nextGaussian() * 0.6 + 0.12) * scale;
                double close = open + delta;
                double hi = Math.max(open, close) + Math.abs(rnd.nextGaussian()) * 0.35 * scale;
                double lo = Math.min(open, close) - Math.abs(rnd.nextGaussian()) * 0.35 * scale;
                bars.add(new Bar("SYNTH_SEED", spec.symbol(), tf, openMs, closeMs, open, hi, lo, close, 300L, true));
                p = close;
            }
        }
        return bars;
    }

    private static double defaultBasePrice(String symbol) {
        return switch (symbol) {
            case "XAUUSD" -> 2650.0;
            case "XAGUSD" -> 31.50;
            case "USDJPY" -> 152.50;
            case "GBPJPY" -> 193.20;
            case "EURJPY" -> 164.80;
            case "EURUSD" -> 1.0850;
            case "GBPUSD" -> 1.2680;
            case "EURGBP" -> 0.8555;
            default -> 1.0000;
        };
    }

    @Override
    public String sourceId() {
        return "SYNTHETIC_DEMO";
    }

    @Override
    public SourceCategory category() {
        return SourceCategory.SYNTHETIC;
    }

    @Override
    public void streamTicks(Consumer<NormalizedTick> consumer) {
        Random rnd = new Random(seed);
        double pip = spec.pipSize();
        double mid = defaultBasePrice(spec.symbol());
        double chopAnchor = mid;
        double normalSpreadPips = switch (spec.profile()) {
            case HIGH_BETA_METAL -> 1.8;
            case HIGH_BETA_CROSS -> 1.4;
            case LIQUID_MAJOR -> 0.7;
            case MEAN_REVERTING_CROSS -> 0.9;
        };

        long emitted = 0;
        double minSp = Double.POSITIVE_INFINITY;
        double maxSp = 0.0;
        double sumSp = 0.0;
        long ts = startUtcMs;
        long firstTs = startUtcMs;
        long lastTs = startUtcMs;

        // 20-minute alternating alpharsix blocks with realistic volatility, efficiency & whipsaw signatures
        int blockSec = 1200;
        for (int sec = 0; sec < totalSeconds; sec++) {
            int blockIdx = sec / blockSec;
            int inBlock = sec % blockSec;
            int mode = blockIdx % 6; // 0=RANGE, 1=BULL_TREND, 2=CHOP, 3=NORMAL, 4=BEAR_TREND, 5=CHOP

            if (inBlock == 0) {
                chopAnchor = mid;
            }

            // Periodic 45-second spread toxicity burst every 3 hours
            boolean spreadSpike = (sec > 4000) && (sec % 10_800 >= 10_700 && sec % 10_800 < 10_745);

            int ticksThisSec = switch (mode) {
                case 0 -> 1; // quiet range
                case 1, 4 -> (inBlock > 20 && inBlock < 950) ? 3 : 1; // active breakout
                case 2, 5 -> 3; // violent whipsaw chop
                default -> 1;
            };

            for (int k = 0; k < ticksThisSec; k++) {
                long tickTs = ts + k * (1000L / ticksThisSec);
                double movePips;
                if (mode == 0) {
                    // LOW_VOL_RANGE
                    movePips = rnd.nextGaussian() * 0.14;
                } else if (mode == 1) {
                    // BULLISH HIGH_VOL_TREND
                    movePips = 0.36 + rnd.nextGaussian() * 0.24;
                } else if (mode == 4) {
                    // BEARISH HIGH_VOL_TREND
                    movePips = -0.36 + rnd.nextGaussian() * 0.24;
                } else if (mode == 2 || mode == 5) {
                    // HIGH_VOL_CHOP: high-amplitude bidirectional whipsaw oscillating around chopAnchor
                    double devPips = (mid - chopAnchor) / pip;
                    double fastCycle = ((sec / 8) % 2 == 0 ? 1.0 : -1.0) * 2.4;
                    double pullBack = -0.14 * devPips;
                    movePips = fastCycle + pullBack + rnd.nextGaussian() * 1.15;
                } else {
                    // NORMAL_MOMENTUM
                    double gentleBias = (blockIdx % 12 < 6) ? 0.04 : -0.04;
                    movePips = gentleBias + rnd.nextGaussian() * 0.32;
                }

                mid = Math.max(pip * 100.0, mid + movePips * pip);
                double spPips = spreadSpike
                        ? spec.maxAbsoluteSpreadPips() * 1.35
                        : Math.max(0.2, normalSpreadPips * (0.9 + rnd.nextDouble() * 0.2));
                double halfSp = spPips * pip * 0.5;
                NormalizedTick tick = NormalizedTick.of("SYNTHETIC_DEMO", spec, tickTs, mid - halfSp, mid + halfSp, pip * 0.1);
                consumer.accept(tick);
                emitted++;
                lastTs = tickTs;
                minSp = Math.min(minSp, spPips);
                maxSp = Math.max(maxSp, spPips);
                sumSp += spPips;
            }
            ts += 1000L;
        }

        this.stats = new DataQualityStats(
                "SYNTHETIC_DEMO", spec.symbol(), emitted, emitted,
                0, 0, 0, 0, 0, pip * 0.1,
                firstTs, lastTs, minSp, maxSp, emitted == 0 ? 0.0 : sumSp / emitted
        );
    }

    public DataQualityStats dataQualityStats() {
        return stats;
    }
}
