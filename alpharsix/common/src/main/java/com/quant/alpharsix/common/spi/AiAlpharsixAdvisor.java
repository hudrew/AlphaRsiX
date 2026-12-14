package com.quant.alpharsix.common.spi;

import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiNewsImpact;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;

import java.util.List;

/**
 * SPI 4: AI cognitive alpharsix advisor (implemented in alpharsix-ai via Spring AI Alibaba 2.0 + LangChain4j).
 */
public interface AiAlpharsixAdvisor {
    String advisorId();

    /** Structured secondary review for gray-zone transitions or high-TF bar closes (masked inputs only). */
    AiAlpharsixAssessment assessAlpharsix(
            MultiTimeframeSnapshot snapshot,
            Timeframe targetTimeframe,
            List<Bar> recentBars
    );

    /** Semantic impact assessment for high-impact economic calendar events. */
    AiNewsImpact evaluateNewsImpact(CalendarEvent event, InstrumentSpec instrument);
}
