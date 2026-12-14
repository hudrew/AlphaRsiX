package com.quant.alpharsix.common.spi;

import com.quant.alpharsix.common.enums.SourceCategory;
import com.quant.alpharsix.common.model.NormalizedTick;

import java.util.function.Consumer;

/**
 * SPI 1: Market data feed abstraction (Phase 1: MT5 CSV; Phase 2: cTrader/WS/FIX).
 */
public interface MarketDataFeed extends AutoCloseable {
    String sourceId();

    SourceCategory category();

    void streamTicks(Consumer<NormalizedTick> consumer);

    @Override
    default void close() {}
}
