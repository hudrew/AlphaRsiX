package com.quant.alpharsix.common.spi;

import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.NormalizedTick;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

import java.util.List;

/**
 * Strictly causal, single-tick-driven 8-timeframe alpharsix detection interface.
 */
public interface MultiTimeframeAlpharsixDetector {
    InstrumentSpec instrumentSpec();

    /** Strictly causal per-tick processing; returns state-change events emitted on this tick. */
    List<AlpharsixEvent> onTick(NormalizedTick tick);

    /** Optional historical closed bar warmup before the first tick (strictly closeTimeUtcMs <= firstTickUtcMs). */
    void seedHistoricalBar(Bar historicalBar);

    /** External push for symbol-relevant high-impact news blackout windows. */
    void updateNewsBlackout(long utcTimestampMs, boolean active, String eventName);

    /** Current 8-timeframe panoramic snapshot. */
    MultiTimeframeSnapshot currentSnapshot();

    /** Current state for a specific timeframe. */
    TimeframeAlpharsixState currentState(Timeframe timeframe);

    /** Reset short-term micro windows after market gap or live feed switchover. */
    void resetShortWindows(long utcNowMs, String reason);
}
