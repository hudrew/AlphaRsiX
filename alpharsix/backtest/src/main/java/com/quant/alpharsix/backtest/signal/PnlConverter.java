package com.quant.alpharsix.backtest.signal;

import com.quant.alpharsix.common.model.InstrumentSpec;

/**
 * Multi-currency PnL converter translating price moves + spread + slippage + commission into USD per 1 standard lot.
 */
public final class PnlConverter {
    private PnlConverter() {}

    /**
     * Compute net USD PnL for 1 standard lot given signed mid-price delta, entry spread, one-way slippage (pips), and ECN commission.
     */
    public static double netPnlUsd(
            InstrumentSpec spec,
            double signedMidDeltaPrice,
            double entrySpreadPips,
            double oneWaySlippagePips,
            double currentMidPrice
    ) {
        double totalCostPips = entrySpreadPips + 2.0 * oneWaySlippagePips;
        double netPriceMove = signedMidDeltaPrice - totalCostPips * spec.pipSize();
        double grossQuotePnl = netPriceMove * spec.contractSize();

        double quoteToUsd;
        if ("USD".equalsIgnoreCase(spec.quoteCurrency())) {
            quoteToUsd = 1.0;
        } else if ("USD".equalsIgnoreCase(spec.baseCurrency()) && currentMidPrice > 1e-9) {
            quoteToUsd = 1.0 / currentMidPrice;
        } else {
            quoteToUsd = spec.quoteToUsdFallbackRate();
        }
        return grossQuotePnl * quoteToUsd - spec.commissionPerLotUsd();
    }
}
