package com.quant.alpharsix.backtest.datasource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * Pluggable K-line market data source adapter contract.
 * Implementations fetch normalized OHLCV bars for ("1m", "1h", "1d") and perform lightweight health probes.
 */
public interface KlineDataSourceAdapter {

    String type();

    default boolean supportsSymbol(KlineDataSourceConfig.SourceEntry source, String symbol) {
        return true;
    }

    default String healthProbeSymbol(KlineDataSourceConfig.SourceEntry source, String preferredSymbol) {
        return preferredSymbol;
    }

    /**
     * Fetch normalized OHLCV bars sorted ascending by openSec (UTC epoch seconds).
     *
     * @param source   configured source entry
     * @param symbol   canonical symbol (e.g. XAUUSD, EURUSD)
     * @param interval normalized interval: "1m", "1h", or "1d"
     * @param limit    desired maximum bar count
     */
    List<KlineBar> fetchOhlc(
            KlineDataSourceConfig.SourceEntry source,
            String symbol,
            String interval,
            int limit
    ) throws Exception;

    /**
     * Lightweight connectivity & data-validity probe used by manual testing and periodic health checks.
     */
    default HealthProbeResult probe(
            KlineDataSourceConfig.SourceEntry source,
            String symbol,
            Path tickDir
    ) {
        long t0 = System.currentTimeMillis();
        try {
            List<KlineBar> bars = fetchOhlc(source, symbol, "1m", 5);
            long latencyMs = System.currentTimeMillis() - t0;
            if (bars == null || bars.isEmpty()) {
                return new HealthProbeResult(false, latencyMs, 0, null, Double.NaN,
                        "数据源返回空 K 线 (" + symbol + ")");
            }
            KlineBar latest = bars.get(bars.size() - 1);
            if (!Double.isFinite(latest.close()) || latest.close() <= 0.0) {
                return new HealthProbeResult(false, latencyMs, bars.size(), null, Double.NaN,
                        "返回价格无效: " + latest.close());
            }
            return new HealthProbeResult(
                    true,
                    latencyMs,
                    bars.size(),
                    Instant.ofEpochSecond(latest.openSec()).toString(),
                    latest.close(),
                    "正常 (" + bars.size() + " 根 1m K线)"
            );
        } catch (Exception ex) {
            long latencyMs = System.currentTimeMillis() - t0;
            String msg = ex.getMessage() == null || ex.getMessage().isBlank()
                    ? ex.getClass().getSimpleName()
                    : ex.getMessage();
            return new HealthProbeResult(false, latencyMs, 0, null, Double.NaN, msg);
        }
    }

    record HealthProbeResult(
            boolean ok,
            long latencyMs,
            int barsReturned,
            String lastBarUtcIso,
            double lastClose,
            String message
    ) {}
}
