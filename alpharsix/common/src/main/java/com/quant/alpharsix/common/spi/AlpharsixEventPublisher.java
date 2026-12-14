package com.quant.alpharsix.common.spi;

import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.AlpharsixSegment;

/**
 * SPI 3: Result publishing abstraction (Phase 1: Memory/CSV/JSON export; Phase 2: Netty TCP/WS/Async DB).
 */
public interface AlpharsixEventPublisher extends AutoCloseable {
    void onAlpharsixEvent(AlpharsixEvent event);

    void onSegmentClosed(AlpharsixSegment segment);

    void onSnapshot(MultiTimeframeSnapshot snapshot);

    @Override
    default void close() {}
}
