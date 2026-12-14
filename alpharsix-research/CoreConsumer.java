import com.quant.alpharsix.common.enums.*;
import com.quant.alpharsix.common.model.*;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import java.util.List;

/** Standalone SDK consumer. Compile with only common, engine and indicator. */
public class CoreConsumer {
    public static void main(String[] args) {
        var spec = new InstrumentSpec("TEST",AssetClass.FX_MAJOR,InstrumentProfile.LIQUID_MAJOR,
                "TEST","USD",List.of(),0.0001,100000,1,7,2.5,0.3,0.6);
        var engine = new DefaultMultiTimeframeEngine(spec,AlpharsixEngineConfig.defaults());
        var indicators = new StreamingIndicatorEngine(spec, IndicatorConfig.defaults(), List.of(), TradingSession.NY_17_V2);
        engine.setClosedBarListener(bar -> {
            var state = engine.currentState(StreamingIndicatorEngine.toPublicTimeframe(bar.timeframe()));
            indicators.onClosedBar(bar,state.alpharsix(),state.direction());
        });
        for (long i=0; i<7200; ++i) engine.onTick(NormalizedTick.of("FIXTURE",spec,1767571200000L+i*1000,
                1.1,1.1001,spec.priceEpsilon()));
        if (indicators.latestSnapshot(Timeframe.M5)==null || Timeframe.PUBLIC_TIMEFRAMES.size()!=8)
            throw new AssertionError("missing core output");
        System.out.println("PASS: standalone SDK, 8 timeframes, M5 close="+indicators.latestSnapshot(Timeframe.M5).closePrice());
    }
}
