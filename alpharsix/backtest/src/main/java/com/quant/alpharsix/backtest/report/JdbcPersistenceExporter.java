package com.quant.alpharsix.backtest.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.AlpharsixSegment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/**
 * Optional JDBC persistence exporter writing structured Phase 1 outputs to the 8 PostgreSQL tables
 * defined in the server schema baseline (classpath:db/schema.sql), including t_instrument_spec, t_engine_run, t_market_bar, t_alpharsix_segment,
 * t_alpharsix_event, t_eval_metric, t_ai_assessment. Never writes raw ticks.
 */
public final class JdbcPersistenceExporter {
    private static final Logger log = LoggerFactory.getLogger(JdbcPersistenceExporter.class);
    private static final ObjectMapper MAPPER = com.quant.alpharsix.ai.util.JsonYamlMappers.json();

    private JdbcPersistenceExporter() {}

    public static void persistAll(
            String jdbcUrl,
            String user,
            String password,
            EngineRunMeta runMeta,
            List<SymbolBacktestPipeline.SymbolRunResult> results
    ) throws SQLException {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            conn.setAutoCommit(false);
            try {
                upsertEngineRun(conn, runMeta);
                for (SymbolBacktestPipeline.SymbolRunResult res : results) {
                    upsertInstrument(conn, res.spec());
                    insertBars(conn, res);
                    insertSegments(conn, res);
                    insertEvents(conn, runMeta.runId(), res.events());
                    insertEvalMetrics(conn, runMeta.runId(), res);
                    insertAiAssessments(conn, runMeta.runId(), res.aiAssessments());
                }
                conn.commit();
                log.info("Persisted runId={} ({} symbols) to PostgreSQL {}", runMeta.runId(), results.size(), jdbcUrl);
            } catch (Exception e) {
                conn.rollback();
                throw e;
            }
        }
    }

    private static void upsertEngineRun(Connection conn, EngineRunMeta meta) throws SQLException {
        String sql = """
                INSERT INTO t_engine_run (run_id, mode, engine_version, config_hash, config_json, created_at_utc_ms)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (run_id) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, meta.runId());
            ps.setString(2, meta.mode());
            ps.setString(3, meta.engineVersion());
            ps.setString(4, meta.configHash());
            ps.setString(5, meta.configJson());
            ps.setLong(6, meta.createdAtUtcMs());
            ps.executeUpdate();
        }
    }

    private static void upsertInstrument(Connection conn, InstrumentSpec s) throws SQLException {
        String sql = """
                INSERT INTO t_instrument_spec (
                    symbol, asset_class, profile, base_currency, quote_currency, affected_news_currencies,
                    pip_size, contract_size, quote_to_usd_fallback_rate, commission_per_lot_usd,
                    max_absolute_spread_pips, default_slippage_normal_pips, default_slippage_stress_pips, updated_at_utc_ms
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (symbol) DO UPDATE SET
                    profile = EXCLUDED.profile,
                    pip_size = EXCLUDED.pip_size,
                    max_absolute_spread_pips = EXCLUDED.max_absolute_spread_pips,
                    updated_at_utc_ms = EXCLUDED.updated_at_utc_ms
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, s.symbol());
            ps.setString(2, s.assetClass().name());
            ps.setString(3, s.profile().name());
            ps.setString(4, s.baseCurrency());
            ps.setString(5, s.quoteCurrency());
            ps.setString(6, String.join(",", s.affectedNewsCurrencies()));
            ps.setDouble(7, s.pipSize());
            ps.setDouble(8, s.contractSize());
            ps.setDouble(9, s.quoteToUsdFallbackRate());
            ps.setDouble(10, s.commissionPerLotUsd());
            ps.setDouble(11, s.maxAbsoluteSpreadPips());
            ps.setDouble(12, s.defaultSlippageNormalPips());
            ps.setDouble(13, s.defaultSlippageStressPips());
            ps.setLong(14, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    private static void insertBars(Connection conn, SymbolBacktestPipeline.SymbolRunResult res) throws SQLException {
        String sql = """
                INSERT INTO t_market_bar (
                    source_id, symbol, timeframe, open_time_utc, close_time_utc,
                    open_price, high_price, low_price, close_price, tick_count, closed
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (source_id, symbol, timeframe, open_time_utc) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int batch = 0;
            for (Timeframe tf : Timeframe.BAR_DETECTOR_TIMEFRAMES) {
                for (SymbolBacktestPipeline.BarWithFeatures bf : res.barsByTf().getOrDefault(tf, List.of())) {
                    Bar b = bf.bar();
                    ps.setString(1, b.sourceId());
                    ps.setString(2, b.symbol());
                    ps.setString(3, b.timeframe().name());
                    ps.setLong(4, b.openTimeUtcMs());
                    ps.setLong(5, b.closeTimeUtcMs());
                    ps.setDouble(6, b.open());
                    ps.setDouble(7, b.high());
                    ps.setDouble(8, b.low());
                    ps.setDouble(9, b.close());
                    ps.setLong(10, b.tickCount());
                    ps.setBoolean(11, b.closed());
                    ps.addBatch();
                    if (++batch % 500 == 0) ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private static void insertSegments(Connection conn, SymbolBacktestPipeline.SymbolRunResult res) throws SQLException {
        String sql = """
                INSERT INTO t_alpharsix_segment (
                    run_id, symbol, timeframe, alpharsix, direction,
                    start_utc_ms, end_utc_ms, duration_sec, bar_count, entry_mid, exit_mid, mfe_atr, mae_atr
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int batch = 0;
            for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
                for (AlpharsixSegment seg : res.segmentsByTf().getOrDefault(tf, List.of())) {
                    ps.setString(1, seg.runId());
                    ps.setString(2, seg.symbol());
                    ps.setString(3, seg.timeframe().name());
                    ps.setString(4, seg.alpharsix().name());
                    ps.setString(5, seg.direction().name());
                    ps.setLong(6, seg.startUtcMs());
                    ps.setLong(7, seg.endUtcMs());
                    ps.setLong(8, seg.durationSec());
                    ps.setInt(9, seg.barCount());
                    ps.setDouble(10, seg.entryMid());
                    ps.setDouble(11, seg.exitMid());
                    ps.setDouble(12, seg.mfeAtr());
                    ps.setDouble(13, seg.maeAtr());
                    ps.addBatch();
                    if (++batch % 500 == 0) ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private static void insertEvents(Connection conn, String runId, List<AlpharsixEvent> events) throws SQLException {
        String sql = """
                INSERT INTO t_alpharsix_event (
                    run_id, source_id, symbol, timeframe, utc_ts, previous_alpharsix, new_alpharsix,
                    direction, strategy_bias, halt_action, confidence, reason_code, feature_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int batch = 0;
            for (AlpharsixEvent ev : events) {
                ps.setString(1, runId);
                ps.setString(2, ev.sourceId());
                ps.setString(3, ev.symbol());
                ps.setString(4, ev.timeframe().name());
                ps.setLong(5, ev.utcTimestampMs());
                ps.setString(6, ev.previousAlpharsix().name());
                ps.setString(7, ev.newAlpharsix().name());
                ps.setString(8, ev.direction().name());
                ps.setString(9, ev.strategyBias().name());
                ps.setString(10, ev.haltAction().name());
                ps.setDouble(11, ev.confidence());
                ps.setString(12, ev.reasonCode());
                ps.setString(13, null);
                ps.addBatch();
                if (++batch % 500 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
    }

    private static void insertEvalMetrics(Connection conn, String runId, SymbolBacktestPipeline.SymbolRunResult res) throws SQLException {
        String sql = """
                INSERT INTO t_eval_metric (
                    run_id, symbol, timeframe, split_type, trend_precision, chop_precision,
                    trend_opp_false_rate, chop_opp_false_rate, delta_tc_atr, delta_tc_p_value,
                    mean_lag, flip_rate, net_expectancy_normal, net_expectancy_stress, gate_passed, metrics_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run_id, symbol, timeframe, split_type) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
                AcceptanceEvaluator.TimeframeEvalResult r = res.oosResults().get(tf);
                if (r == null) continue;
                ps.setString(1, runId);
                ps.setString(2, res.spec().symbol());
                ps.setString(3, tf.name());
                ps.setString(4, r.splitType());
                ps.setDouble(5, r.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_TREND));
                ps.setDouble(6, r.confusionMatrix().precision(MarketAlpharsix.HIGH_VOL_CHOP));
                ps.setDouble(7, r.confusionMatrix().trendOppositeFalseAlarmRate());
                ps.setDouble(8, r.confusionMatrix().chopOppositeFalseAlarmRate());
                ps.setDouble(9, r.separation().deltaTcAtr());
                ps.setDouble(10, r.separation().deltaTcPValue());
                ps.setDouble(11, r.trendEpisodes().meanLag());
                ps.setDouble(12, r.flipRate());
                ps.setDouble(13, r.quantSignalProbe().fixedNormal().netExpectancyUsd());
                ps.setDouble(14, r.quantSignalProbe().fixedStress().netExpectancyUsd());
                ps.setBoolean(15, r.allGatesPassed());
                ps.setString(16, null);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void insertAiAssessments(Connection conn, String runId, List<AiAlpharsixAssessment> list) throws SQLException {
        String sql = """
                INSERT INTO t_ai_assessment (
                    input_hash, run_id, symbol, timeframe, utc_ts, provider, model,
                    ai_alpharsix, ai_direction, ai_confidence, agree_with_quant, veto_recommended,
                    key_patterns_json, reasoning_summary, latency_ms, from_cache
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (input_hash) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int batch = 0;
            for (AiAlpharsixAssessment a : list) {
                ps.setString(1, a.inputHash());
                ps.setString(2, runId);
                ps.setString(3, a.symbol());
                ps.setString(4, a.timeframe().name());
                ps.setLong(5, a.utcTimestampMs());
                ps.setString(6, a.provider());
                ps.setString(7, a.model());
                ps.setString(8, a.aiAlpharsix().name());
                ps.setString(9, a.aiDirection().name());
                ps.setDouble(10, a.aiConfidence());
                ps.setBoolean(11, a.agreeWithQuant());
                ps.setBoolean(12, a.vetoRecommended());
                try {
                    ps.setString(13, MAPPER.writeValueAsString(a.keyPatterns()));
                } catch (Exception e) {
                    ps.setString(13, "[]");
                }
                ps.setString(14, a.reasoningSummary());
                ps.setLong(15, a.latencyMs());
                ps.setBoolean(16, a.fromCache());
                ps.addBatch();
                if (++batch % 200 == 0) ps.executeBatch();
            }
            ps.executeBatch();
        }
    }
}
