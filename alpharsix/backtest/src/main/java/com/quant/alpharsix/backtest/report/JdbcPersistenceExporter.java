package com.quant.alpharsix.backtest.report;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.SymbolBacktestPipeline;
import com.quant.alpharsix.backtest.metrics.AcceptanceEvaluator;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.AlpharsixEvent;
import com.quant.alpharsix.common.model.AlpharsixSegment;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Optional JDBC archive for Phase 1 backtests. Requires the control-plane database migrations.
 */
public final class JdbcPersistenceExporter {
    private static final Logger log = LoggerFactory.getLogger(JdbcPersistenceExporter.class);
    private static final String BAR_RULE_VERSION = "bar-v1";

    private JdbcPersistenceExporter() {}

    public record ArchiveInput(String quoteKind, String quoteSha256, String warmupSha256, String calendarSha256) {
        public ArchiveInput {
            Objects.requireNonNull(quoteSha256, "Quote feed must finish before archiving");
        }

        public static ArchiveInput of(String kind, String quoteSha256, List<Bar> warmup, List<CalendarEvent> news) {
            return new ArchiveInput(kind, quoteSha256, hash(warmup), hash(news));
        }
    }

    private record RunInput(ArchiveInput input, InstrumentSpec spec, String sourceId,
                            long firstTickUtcMs, long lastTickUtcMs, long validTicks) {}

    public static void persistAll(
            String jdbcUrl,
            String user,
            String password,
            EngineRunMeta runMeta,
            List<SymbolBacktestPipeline.SymbolRunResult> results,
            Map<String, ArchiveInput> archiveInputs
    ) throws SQLException {
        var ordered = results.stream().sorted(Comparator.comparing(result -> result.spec().symbol())).toList();
        var inputs = ordered.stream().map(result -> describeInput(result, archiveInputs)).toList();
        String archiveSha256 = hash(List.of(runMeta, inputs));
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            conn.setAutoCommit(false);
            try {
                if (insertEngineRun(conn, runMeta, archiveSha256)) {
                    for (int i = 0; i < ordered.size(); i++) {
                        persistSymbol(conn, runMeta, ordered.get(i), inputs.get(i));
                    }
                }
                conn.commit();
                log.info("Archived runId={} ({} symbols) in PostgreSQL", runMeta.runId(), results.size());
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof SQLException sql && "42703".equals(sql.getSQLState())) {
                    throw new SQLException("Backtest archive schema is outdated. Run control-plane Flyway migrations first.",
                            sql.getSQLState(), sql);
                }
                throw e;
            }
        }
    }

    private static RunInput describeInput(SymbolBacktestPipeline.SymbolRunResult res, Map<String, ArchiveInput> inputs) {
        var dq = res.dataQuality();
        return new RunInput(Objects.requireNonNull(inputs.get(res.spec().symbol()), "Missing archive input for " + res.spec().symbol()),
                res.spec(), dq.sourceId(), dq.firstTickUtcMs(), dq.lastTickUtcMs(), dq.validTicksEmitted());
    }

    private static void persistSymbol(Connection conn, EngineRunMeta run, SymbolBacktestPipeline.SymbolRunResult res,
                                      RunInput input) throws SQLException {
        String aggregationSha = hash(List.of(BAR_RULE_VERSION, run.engineVersion(), run.configHash(),
                input.input().warmupSha256(), input.spec().pipSize()));
        String seriesId = hash(List.of(input.sourceId(), input.spec().symbol(), input.input().quoteKind(),
                input.input().quoteSha256(), aggregationSha));
        insertRunInput(conn, run.runId(), input, seriesId, aggregationSha);
        upsertInstrument(conn, res.spec());
        insertBars(conn, res, seriesId);
        insertSegments(conn, res);
        insertEvents(conn, run.runId(), res.events());
        insertEvalMetrics(conn, run.runId(), res);
        insertAiAssessments(conn, run.runId(), res.aiAssessments());
    }

    private static boolean insertEngineRun(Connection conn, EngineRunMeta meta, String archiveSha256) throws SQLException {
        String sql = """
                INSERT INTO t_engine_run (run_id, mode, engine_version, config_hash, config_json, created_at_utc_ms, archive_sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run_id) DO NOTHING
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, meta.runId());
            ps.setString(2, meta.mode());
            ps.setString(3, meta.engineVersion());
            ps.setString(4, meta.configHash());
            ps.setString(5, meta.configJson());
            ps.setLong(6, meta.createdAtUtcMs());
            ps.setString(7, archiveSha256);
            if (ps.executeUpdate() == 1) return true;
        }
        try (var ps = conn.prepareStatement("SELECT archive_sha256 FROM t_engine_run WHERE run_id = ?")) {
            ps.setString(1, meta.runId());
            try (var rows = ps.executeQuery()) {
                if (rows.next() && archiveSha256.equals(rows.getString(1))) return false;
            }
        }
        throw new SQLException("Run ID is already archived with different or unverified inputs: " + meta.runId());
    }

    private static void insertRunInput(Connection conn, String runId, RunInput input, String seriesId,
                                       String aggregationSha) throws SQLException {
        try (var ps = conn.prepareStatement("""
                INSERT INTO t_market_bar_series (series_id, source_id, symbol, input_sha256, aggregation_sha)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (series_id) DO NOTHING
                """)) {
            ps.setString(1, seriesId);
            ps.setString(2, input.sourceId());
            ps.setString(3, input.spec().symbol());
            ps.setString(4, input.input().quoteSha256());
            ps.setString(5, aggregationSha);
            ps.executeUpdate();
        }
        try (var ps = conn.prepareStatement("""
                INSERT INTO t_run_input (run_id, symbol, series_id, input_manifest, instrument_snapshot)
                VALUES (?, ?, ?, ?::jsonb, ?::jsonb)
                """)) {
            ps.setString(1, runId);
            ps.setString(2, input.spec().symbol());
            ps.setString(3, seriesId);
            ps.setString(4, json(Map.of("version", 1, "sources", input.input(), "firstTickUtcMs", input.firstTickUtcMs(),
                    "lastTickUtcMs", input.lastTickUtcMs(), "validTicks", input.validTicks())));
            ps.setString(5, json(input.spec()));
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
                    asset_class = EXCLUDED.asset_class,
                    profile = EXCLUDED.profile,
                    base_currency = EXCLUDED.base_currency,
                    quote_currency = EXCLUDED.quote_currency,
                    affected_news_currencies = EXCLUDED.affected_news_currencies,
                    pip_size = EXCLUDED.pip_size,
                    contract_size = EXCLUDED.contract_size,
                    quote_to_usd_fallback_rate = EXCLUDED.quote_to_usd_fallback_rate,
                    commission_per_lot_usd = EXCLUDED.commission_per_lot_usd,
                    max_absolute_spread_pips = EXCLUDED.max_absolute_spread_pips,
                    default_slippage_normal_pips = EXCLUDED.default_slippage_normal_pips,
                    default_slippage_stress_pips = EXCLUDED.default_slippage_stress_pips,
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

    private static void insertBars(Connection conn, SymbolBacktestPipeline.SymbolRunResult res, String seriesId) throws SQLException {
        String sql = """
                INSERT INTO t_market_bar (
                    source_id, symbol, timeframe, open_time_utc, close_time_utc,
                    open_price, high_price, low_price, close_price, tick_count, closed, series_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (source_id, symbol, timeframe, open_time_utc, series_id) DO UPDATE SET closed = EXCLUDED.closed
                WHERE (t_market_bar.close_time_utc, t_market_bar.open_price, t_market_bar.high_price,
                       t_market_bar.low_price, t_market_bar.close_price, t_market_bar.tick_count, t_market_bar.closed)
                    = (EXCLUDED.close_time_utc, EXCLUDED.open_price, EXCLUDED.high_price, EXCLUDED.low_price,
                       EXCLUDED.close_price, EXCLUDED.tick_count, EXCLUDED.closed)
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
                    ps.setString(12, seriesId);
                    ps.addBatch();
                    if (++batch % 500 == 0) flushBars(ps);
                }
            }
            flushBars(ps);
        }
    }

    private static void flushBars(PreparedStatement ps) throws SQLException {
        for (int count : ps.executeBatch()) {
            if (count == 0) {
                throw new SQLException("Conflicting Bar data for an existing quote series. Check input and aggregation versions.");
            }
        }
    }

    private static void insertSegments(Connection conn, SymbolBacktestPipeline.SymbolRunResult res) throws SQLException {
        String sql = """
                INSERT INTO t_alpharsix_segment (
                    run_id, symbol, timeframe, alpharsix, direction,
                    start_utc_ms, end_utc_ms, duration_sec, bar_count, entry_mid, exit_mid, mfe_atr, mae_atr, seq_no
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int batch = 0;
            for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
                long sequence = 0;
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
                    setFiniteOrNull(ps, 12, seg.mfeAtr());
                    setFiniteOrNull(ps, 13, seg.maeAtr());
                    ps.setLong(14, ++sequence);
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
                    direction, strategy_bias, halt_action, confidence, reason_code, seq_no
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
                ps.setLong(13, (long) batch + 1);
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
                    mean_lag, flip_rate, net_expectancy_normal, net_expectancy_stress, gate_passed, metrics_json,
                    sample_count, diagnostic_only
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (var split : List.of(res.inSampleResults(), res.oosResults())) {
                for (var r : split.values()) {
                    addMetric(ps, runId, res.spec().symbol(), r);
                }
            }
            ps.executeBatch();
        }
    }

    private static void addMetric(PreparedStatement ps, String runId, String symbol,
                                  AcceptanceEvaluator.TimeframeEvalResult r) throws SQLException {
        var cm = r.confusionMatrix();
        var normal = r.quantSignalProbe().fixedNormal();
        var stress = r.quantSignalProbe().fixedStress();
        var sep = r.separation();
        boolean micro = r.timeframe() == Timeframe.MICRO;
        var missing = new TreeMap<String, String>();
        boolean trendPredictions = hasPredictions(r, MarketAlpharsix.HIGH_VOL_TREND);
        boolean chopPredictions = hasPredictions(r, MarketAlpharsix.HIGH_VOL_CHOP);
        ps.setString(1, runId);
        ps.setString(2, symbol);
        ps.setString(3, r.timeframe().name());
        ps.setString(4, r.splitType());
        metric(ps, 5, "trend_precision", cm.precision(MarketAlpharsix.HIGH_VOL_TREND), trendPredictions, "NO_PREDICTIONS", missing);
        metric(ps, 6, "chop_precision", cm.precision(MarketAlpharsix.HIGH_VOL_CHOP), chopPredictions, "NO_PREDICTIONS", missing);
        metric(ps, 7, "trend_opp_false_rate", cm.trendOppositeFalseAlarmRate(), trendPredictions, "NO_PREDICTIONS", missing);
        metric(ps, 8, "chop_opp_false_rate", cm.chopOppositeFalseAlarmRate(), chopPredictions, "NO_PREDICTIONS", missing);
        metric(ps, 9, "delta_tc_atr", sep.deltaTcAtr(), sep.trendReturnSamples() > 0 && sep.chopReturnSamples() > 0,
                "EMPTY_COMPARISON_GROUP", missing);
        metric(ps, 10, "delta_tc_p_value", sep.deltaTcPValue(), sep.trendReturnSamples() >= 2 && sep.chopReturnSamples() >= 2,
                "INSUFFICIENT_GROUP_SAMPLES", missing);
        metric(ps, 11, "mean_lag", r.trendEpisodes().meanLag(), r.trendEpisodes().detectedEpisodes() > 0, "NO_DETECTIONS", missing);
        metric(ps, 12, "flip_rate", r.flipRate(), r.sampleCount() >= 2, "INSUFFICIENT_SAMPLES", missing);
        metric(ps, 13, "net_expectancy_normal", normal.netExpectancyUsd(), normal.trades() > 0, "NO_TRADES", missing);
        metric(ps, 14, "net_expectancy_stress", stress.netExpectancyUsd(), stress.trades() > 0, "NO_TRADES", missing);
        ps.setBoolean(15, r.allGatesPassed());
        ps.setString(16, json(Map.of("version", 1, "gates", r.gates(), "splitSamples", r.sampleCount(),
                "normalTrades", normal.trades(), "stressTrades", stress.trades(), "missingMetrics", missing,
                "trendReturnSamples", sep.trendReturnSamples(), "chopReturnSamples", sep.chopReturnSamples(),
                "meanLagUnit", micro ? "SECONDS" : "BARS", "flipRateUnit", micro ? "PER_HOUR" : "PER_10_BARS")));
        ps.setLong(17, cm.total());
        ps.setBoolean(18, r.diagnosticOnly());
        ps.addBatch();
    }

    private static boolean hasPredictions(AcceptanceEvaluator.TimeframeEvalResult r, MarketAlpharsix prediction) {
        for (var actual : MarketAlpharsix.values()) {
            if (r.confusionMatrix().count(actual, prediction) > 0) return true;
        }
        return false;
    }

    private static void metric(PreparedStatement ps, int index, String name, double value, boolean available,
                               String unavailableReason, Map<String, String> missing) throws SQLException {
        if (!available || !Double.isFinite(value)) {
            missing.put(name, available ? "NON_FINITE" : unavailableReason);
            ps.setNull(index, Types.DOUBLE);
            return;
        }
        ps.setDouble(index, value);
    }

    private static void setFiniteOrNull(PreparedStatement ps, int index, double value) throws SQLException {
        if (Double.isFinite(value)) {
            ps.setDouble(index, value);
        } else {
            ps.setNull(index, Types.DOUBLE);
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
        try (var assessment = conn.prepareStatement(sql);
             var response = conn.prepareStatement("""
                     INSERT INTO t_ai_response (input_hash, response_sha256, response)
                     VALUES (?, ?, ?::jsonb) ON CONFLICT DO NOTHING
                     """);
             var usage = conn.prepareStatement("""
                     INSERT INTO t_ai_usage (
                         run_id, symbol, seq_no, input_hash, response_sha256, timeframe, utc_ts, provider, model, latency_ms, from_cache
                     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                     """)) {
            int batch = 0;
            for (AiAlpharsixAssessment a : list) {
                addAiAssessment(assessment, runId, a);
                addAiResponseAndUsage(response, usage, runId, batch + 1L, a);
                if (++batch % 200 == 0) {
                    assessment.executeBatch();
                    response.executeBatch();
                    usage.executeBatch();
                }
            }
            assessment.executeBatch();
            response.executeBatch();
            usage.executeBatch();
        }
    }

    private static void addAiAssessment(PreparedStatement ps, String runId, AiAlpharsixAssessment a) throws SQLException {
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
        ps.setString(13, json(a.keyPatterns()));
        ps.setString(14, a.reasoningSummary());
        ps.setLong(15, a.latencyMs());
        ps.setBoolean(16, a.fromCache());
        ps.addBatch();
    }

    private record AiResponse(String provider, String model, String alpharsix, String direction, double confidence,
                              boolean agreeWithQuant, boolean vetoRecommended, List<String> patterns, String reasoning) {}

    private static void addAiResponseAndUsage(PreparedStatement response, PreparedStatement usage, String runId,
                                              long sequence, AiAlpharsixAssessment a) throws SQLException {
        String responseJson = json(new AiResponse(a.provider(), a.model(), a.aiAlpharsix().name(), a.aiDirection().name(),
                a.aiConfidence(), a.agreeWithQuant(), a.vetoRecommended(), a.keyPatterns(), a.reasoningSummary()));
        String digest = CryptoHashUtils.sha256Hex(responseJson);
        response.setString(1, a.inputHash());
        response.setString(2, digest);
        response.setString(3, responseJson);
        response.addBatch();
        usage.setString(1, runId);
        usage.setString(2, a.symbol());
        usage.setLong(3, sequence);
        usage.setString(4, a.inputHash());
        usage.setString(5, digest);
        usage.setString(6, a.timeframe().name());
        usage.setLong(7, a.utcTimestampMs());
        usage.setString(8, a.provider());
        usage.setString(9, a.model());
        usage.setLong(10, a.latencyMs());
        usage.setBoolean(11, a.fromCache());
        usage.addBatch();
    }

    private static String hash(Object value) {
        return CryptoHashUtils.sha256Hex(json(value));
    }

    private static String json(Object value) {
        try {
            return JsonYamlMappers.orderedJson().writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Cannot serialize backtest archive value", ex);
        }
    }
}
