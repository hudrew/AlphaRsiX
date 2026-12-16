package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.backtest.loader.*;
import com.quant.alpharsix.common.model.*;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.junit.jupiter.api.Test;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaContractsTest {
    @Test void versionsAndIntervals() {
        var registry = InstrumentRegistry.builtInDefaults();
        assertEquals(12,registry.all().size());
        List<InstrumentCatalog.Version> rows = new ArrayList<>();
        for (var spec : registry.all()) {
            for (String venue : List.of("V1","V2")) for (String month : List.of("M1","M2")) {
                var key = new InstrumentCatalog.Key(venue,"FEED",spec.symbol(),"TEST",month);
                rows.add(new InstrumentCatalog.Version(key,"v1",1,2,spec));
                rows.add(new InstrumentCatalog.Version(key,"v2",2,3,spec));
            }
        }
        var catalog = new InstrumentCatalog(rows);
        for (var row : rows) {
            assertSame(row,catalog.resolve(row.key(),row.fromMs()));
            assertThrows(IllegalArgumentException.class, () -> catalog.resolve(row.key(),3));
        }
        rows.add(rows.getFirst());
        assertThrows(IllegalArgumentException.class, () -> new InstrumentCatalog(rows));
    }

    @Test void rejectsUnknownReconstructedOrUnsealedSources() throws Exception {
        var proof = AlphaReplay.JSON.createObjectNode();
        proof.put("venue","V").put("source","S").put("symbol","EURUSD").put("kind","ORIGINAL_BID_ASK")
                .put("license","demo").put("start_ms",1).put("end_ms",3).put("holdout_start_ms",3)
                .put("clock","US_DST_EET").put("calendar","NY_17_V2").put("instrument_type","SPOT")
                .put("split","TRAIN").put("sha256","raw").put("spec_sha256","spec");
        assertEquals("V",ResearchPartition.training(proof,"EURUSD","raw","spec").venue());
        for (String field : List.of("license","venue","kind","clock","instrument_type","spec_sha256","source","holdout_start_ms")) {
            var invalid = proof.deepCopy();
            invalid.remove(field);
            assertThrows(IllegalArgumentException.class, () -> ResearchPartition.training(invalid,"EURUSD","raw","spec"));
        }
        proof.put("kind","M1_REBUILT");
        assertThrows(IllegalArgumentException.class, () -> ResearchPartition.training(proof,"EURUSD","raw","spec"));
    }

    @Test void factorPrefixIsExact() {
        var spec = InstrumentRegistry.builtInDefaults().require("EURUSD");
        var shortRun = sampler(spec);
        var fullRun = sampler(spec);
        var ticks = new int[1];
        SyntheticTickFeed.defaultDemo(spec,5).streamTicks(t -> {
            if (++ticks[0] <= 25000) shortRun.onTick(t);
            fullRun.onTick(t);
        });
        assertTrue(ticks[0] >= 30000);
        assertFalse(shortRun.samples().isEmpty());
        assertEquals(shortRun.samples(),fullRun.samples().stream().filter(s -> s.decision_seq() <= 25000).toList());
    }

    private AlphaSampler sampler(InstrumentSpec spec) {
        var sampler = new AlphaSampler(new DefaultMultiTimeframeEngine(spec, AlpharsixEngineConfig.defaults()),
                new StreamingIndicatorEngine(spec,IndicatorConfig.defaults(),List.of(),TradingSession.NY_17_V2),
                "test","raw","feed",5000);
        SyntheticTickFeed.generateWarmupBars(spec).forEach(sampler::seed);
        return sampler;
    }
}
