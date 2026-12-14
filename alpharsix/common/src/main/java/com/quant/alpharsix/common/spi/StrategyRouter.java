package com.quant.alpharsix.common.spi;

import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.AlpharsixEvent;

import java.util.List;

/**
 * SPI 5 (Reserved for Phase 2): Downstream strategy routing interface decoupled from alpharsix detection.
 */
public interface StrategyRouter {
    void onMultiTimeframeUpdate(MultiTimeframeSnapshot snapshot, List<AlpharsixEvent> events);
}
