package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.backtest.labeler.CompactEvalSeries;
import com.quant.alpharsix.backtest.metrics.SessionSlicer;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.util.ArrayList;
import java.util.List;

/**
 * Unconditional All-Time and Static Active-Session (07:00-20:00 UTC) momentum baselines.
 */
public final class UnconditionalBaseline {
    private UnconditionalBaseline() {}

    public record BaselineResult(
            StandardHorizonSignalProbe.SlippageTierStats unconditionalNormal,
            StandardHorizonSignalProbe.SlippageTierStats staticActiveSessionNormal
    ) {}

    public static BaselineResult evaluate(CompactEvalSeries s, Timeframe tf, InstrumentSpec spec) {
        List<Double> allPnls = new ArrayList<>();
        List<Double> activePnls = new ArrayList<>();

        boolean isMicro = (tf == Timeframe.MICRO);
        int step = isMicro ? 180 : tf.evalHorizonUnits();
        int n = s.size();

        for (int i = 1; i + step < n; i += Math.max(1, step)) {
            if (!s.isValidHorizon(i)) continue;
            int dir = s.mid(i) >= s.mid(i - 1) ? 1 : -1;
            double delta = dir * (s.mid(i + step) - s.mid(i));
            double pnl = PnlConverter.netPnlUsd(spec, delta, s.spreadPips(i), spec.defaultSlippageNormalPips(), s.mid(i));
            allPnls.add(pnl);
            if (SessionSlicer.isActiveSession(s.utcMs(i))) {
                activePnls.add(pnl);
            }
        }
        return new BaselineResult(
                StandardHorizonSignalProbe.summarize(allPnls),
                StandardHorizonSignalProbe.summarize(activePnls)
        );
    }
}
