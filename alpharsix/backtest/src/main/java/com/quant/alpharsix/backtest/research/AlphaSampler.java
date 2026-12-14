package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.model.*;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static com.quant.alpharsix.common.enums.Timeframe.*;

/** No label dependency. Consume the finished tick, never the intermediate M5 listener state. */
final class AlphaSampler {
    record Sample(String sample_id, String instrument_id, String timeframe, String feature_set,
                  long bar_close_ms, long signal_available_ms, long max_input_available_ms, long decision_seq,
                  String alpharsix, int direction, long h1_close_ms, int h1_direction, boolean execution_halt,
                  boolean warmup_ready, double close, double atr, double pos10, double adx, double ema9,
                  double ema21, double vwap, String volume_mode, int factor_mtf, double factor_rev,
                  String reason_code) {}

    private final DefaultMultiTimeframeEngine engine;
    private final StreamingIndicatorEngine indicators;
    private final String version, identity;
    private final long maxAge;
    private final List<Sample> samples = new ArrayList<>();
    private long seq, h1Close = Long.MIN_VALUE;
    private Bar closed;
    private boolean trend;

    AlphaSampler(DefaultMultiTimeframeEngine engine, StreamingIndicatorEngine indicators,
                 String version, String raw, String source, long maxAge) {
        this.engine = engine;
        this.indicators = indicators;
        this.version = version;
        this.maxAge = maxAge;
        identity = raw + "|" + source + "|" + engine.instrumentSpec().symbol() + "|M5|" + version + "|";
        engine.setClosedBarListener(b -> {
            if (b.timeframe() == H1) h1Close = b.closeTimeUtcMs();
            if (b.timeframe() == M5) closed = b;
        });
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    void seed(Bar b) {
        engine.seedHistoricalBar(b);
        indicators.seedHistoricalBar(b);
        if (b.timeframe() == H1) h1Close = b.closeTimeUtcMs();
    }

    List<Sample> samples() { return List.copyOf(samples); }

    void onTick(NormalizedTick tick) {
        ++seq;
        engine.onTick(tick);
        if (closed == null) return;
        Bar b = closed;
        closed = null;
        var m = engine.currentState(M5);
        var h = engine.currentState(H1);
        boolean halt = engine.currentState(MICRO).alpharsix() == MarketAlpharsix.HALT;
        var ind = indicators.onClosedBar(b, halt ? MarketAlpharsix.HALT : m.alpharsix(), m.direction());
        boolean previous = trend;
        trend = m.alpharsix() == MarketAlpharsix.HIGH_VOL_TREND;
        if (!trend || previous) return;
        long time = tick.utcTimestampMs();
        boolean ready = m.warmupComplete() && h.warmupComplete() && ind.warmedUp();
        int dir = m.direction().sign();
        int hdir = h.direction().sign();
        double atr = Math.max(engine.currentBarAtr20(M5), engine.instrumentSpec().priceEpsilon());
        String reason = h1Close == Long.MIN_VALUE || !h.warmupComplete() ? "UNKNOWN_H1"
                : !ready ? "WARMUP" : halt ? "HALT" : dir == 0 ? "NO_DIRECTION"
                : time - b.closeTimeUtcMs() > maxAge || time - h1Close >= H1.durationMs() ? "STALE" : "";
        String id = HexFormat.of().formatHex(sha256(
                (identity + time + "|" + seq).getBytes(StandardCharsets.UTF_8)));
        samples.add(new Sample(id, tick.symbol(),"M5",version,b.closeTimeUtcMs(),time,time,seq,
                m.alpharsix().name(),dir,h1Close,hdir,halt,ready,b.close(),atr,m.rangePosition(),m.adx(),
                ind.ema9(),ind.ema21(),ind.vwap(),"QUOTE_COUNT",dir * hdir,(ind.vwap() - b.close()) / atr,reason));
    }
}
