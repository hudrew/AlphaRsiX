package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Optional, non-blocking PostgreSQL persistence service for closed market bars,
 * economic calendar events, macro factor snapshots, datasource health audit logs,
 * and alert lifecycle events.
 *
 * <p>Cold/Hot Tiering Rule: NEVER insert raw high-frequency ticks or unclosed bars.</p>
 */
@Slf4j
@Service
public class MarketDataPersistenceService {

    private static final String LIVE_SERIES_ID = "0".repeat(64);

    private final ObjectProvider<JdbcClient> jdbcClientProvider;
    private final ObjectProvider<TransactionOperations> txProvider;

    public MarketDataPersistenceService(
            ObjectProvider<JdbcClient> jdbcClientProvider,
            ObjectProvider<TransactionOperations> txProvider
    ) {
        this.jdbcClientProvider = jdbcClientProvider;
        this.txProvider = txProvider;
    }

    public boolean isAvailable() {
        return jdbc() != null;
    }

    /**
     * Upserts strictly CLOSED bars into existing {@code t_market_bar}.
     * Raw ticks and unclosed in-progress bars are skipped.
     */
    public int persistClosedBars(Collection<Bar> bars) {
        JdbcClient db = jdbc();
        if (db == null || bars == null || bars.isEmpty()) {
            return 0;
        }
        List<Bar> closedBars = bars.stream()
                .filter(b -> b != null && b.closed() && b.timeframe() != null
                        && b.symbol() != null && !b.symbol().isBlank()
                        && b.closeTimeUtcMs() > b.openTimeUtcMs()
                        && b.tickCount() >= 0L
                        && Double.isFinite(b.open()) && Double.isFinite(b.high())
                        && Double.isFinite(b.low()) && Double.isFinite(b.close())
                        && b.open() >= b.low() && b.open() <= b.high()
                        && b.close() >= b.low() && b.close() <= b.high())
                .toList();
        if (closedBars.isEmpty()) {
            return 0;
        }
        try {
            tx().executeWithoutResult(status -> {
                for (Bar bar : closedBars) {
                    String sourceId = bar.sourceId() != null && !bar.sourceId().isBlank() ? bar.sourceId() : "LIVE";
                    db.sql("""
                                    INSERT INTO t_market_bar (
                                        source_id, symbol, timeframe, open_time_utc, close_time_utc,
                                        open_price, high_price, low_price, close_price, tick_count, closed, series_id
                                    ) VALUES (
                                        :sourceId, :symbol, :timeframe, :openTime, :closeTime,
                                        :openPrice, :highPrice, :lowPrice, :closePrice, :tickCount, TRUE, :seriesId
                                    )
                                    ON CONFLICT (source_id, symbol, timeframe, open_time_utc, series_id) DO UPDATE SET
                                        close_time_utc = EXCLUDED.close_time_utc,
                                        open_price = EXCLUDED.open_price,
                                        high_price = EXCLUDED.high_price,
                                        low_price = EXCLUDED.low_price,
                                        close_price = EXCLUDED.close_price,
                                        tick_count = EXCLUDED.tick_count,
                                        closed = TRUE
                                    """)
                            .param("sourceId", truncate(sourceId, 32))
                            .param("symbol", truncate(bar.symbol(), 24))
                            .param("timeframe", truncate(bar.timeframe().name(), 12))
                            .param("openTime", bar.openTimeUtcMs())
                            .param("closeTime", bar.closeTimeUtcMs())
                            .param("openPrice", bar.open())
                            .param("highPrice", bar.high())
                            .param("lowPrice", bar.low())
                            .param("closePrice", bar.close())
                            .param("tickCount", bar.tickCount())
                            .param("seriesId", LIVE_SERIES_ID)
                            .update();
                }
            });
            return closedBars.size();
        } catch (Exception ex) {
            log.warn("Non-blocking closed-bar persistence failed: {}", ex.getMessage());
            return 0;
        }
    }

    /**
     * Upserts calendar events into existing {@code t_calendar_event}.
     */
    public int persistCalendarEvents(Collection<EconomicCalendarService.CalendarItem> items) {
        JdbcClient db = jdbc();
        if (db == null || items == null || items.isEmpty()) {
            return 0;
        }
        List<EconomicCalendarService.CalendarItem> valid = items.stream()
                .filter(i -> i != null && i.eventId() != null && !i.eventId().isBlank())
                .toList();
        if (valid.isEmpty()) {
            return 0;
        }
        try {
            tx().executeWithoutResult(status -> {
                for (EconomicCalendarService.CalendarItem item : valid) {
                    db.sql("""
                                    INSERT INTO t_calendar_event (
                                        event_id, currency, country, importance, event_name,
                                        event_utc_ms, blackout_start_utc_ms, blackout_end_utc_ms,
                                        actual_val, forecast_val, previous_val
                                    ) VALUES (
                                        :eventId, :currency, :country, :importance, :eventName,
                                        :eventUtcMs, :blackoutStart, :blackoutEnd,
                                        :actualVal, :forecastVal, :previousVal
                                    )
                                    ON CONFLICT (event_id) DO UPDATE SET
                                        currency = EXCLUDED.currency,
                                        country = EXCLUDED.country,
                                        importance = EXCLUDED.importance,
                                        event_name = EXCLUDED.event_name,
                                        event_utc_ms = EXCLUDED.event_utc_ms,
                                        blackout_start_utc_ms = EXCLUDED.blackout_start_utc_ms,
                                        blackout_end_utc_ms = EXCLUDED.blackout_end_utc_ms,
                                        actual_val = EXCLUDED.actual_val,
                                        forecast_val = EXCLUDED.forecast_val,
                                        previous_val = EXCLUDED.previous_val
                                    """)
                            .param("eventId", truncate(item.eventId(), 64))
                            .param("currency", truncate(nonBlank(item.currency(), "USD"), 12))
                            .param("country", truncate(nullToEmpty(item.country()), 32))
                            .param("importance", truncate(nonBlank(item.importance(), "MEDIUM"), 16))
                            .param("eventName", truncate(nonBlank(item.eventName(), "Event"), 256))
                            .param("eventUtcMs", item.eventUtcMs())
                            .param("blackoutStart", item.blackoutStartUtcMs())
                            .param("blackoutEnd", item.blackoutEndUtcMs())
                            .param("actualVal", truncateNullable(item.actual(), 64))
                            .param("forecastVal", truncateNullable(item.forecast(), 64))
                            .param("previousVal", truncateNullable(item.previous(), 64))
                            .update();
                }
            });
            return valid.size();
        } catch (Exception ex) {
            log.warn("Non-blocking calendar persistence failed: {}", ex.getMessage());
            return 0;
        }
    }

    public boolean deleteCalendarEvent(String eventId) {
        JdbcClient db = jdbc();
        if (db == null || eventId == null || eventId.isBlank()) {
            return false;
        }
        try {
            return db.sql("DELETE FROM t_calendar_event WHERE event_id = :id")
                    .param("id", truncate(eventId.trim(), 64))
                    .update() > 0;
        } catch (Exception ex) {
            log.warn("Non-blocking calendar delete failed for {}: {}", eventId, ex.getMessage());
            return false;
        }
    }

    public void recordMacroSnapshot(Map<String, Object> context) {
        JdbcClient db = jdbc();
        if (db == null || context == null || context.isEmpty()) {
            return;
        }
        try {
            long capturedAt = context.get("fetchedAtUtcMs") instanceof Number n
                    ? n.longValue()
                    : System.currentTimeMillis();
            String sourceId = truncate(firstString(context, "activeSourceId", "sourceId", "source"), 64);
            if (sourceId.isBlank()) {
                sourceId = "unknown";
            }
            String regimeLabel = truncateNullable(firstString(context, "regimeLabel", "riskRegime", "summary"), 64);
            boolean stale = Boolean.TRUE.equals(context.get("stale"));
            String payloadJson = JsonYamlUtils.writeJsonUnchecked(context);
            db.sql("""
                            INSERT INTO t_macro_factor_snapshot (
                                captured_at_utc_ms, source_id, regime_label, stale, payload_json
                            ) VALUES (
                                :capturedAt, :sourceId, :regimeLabel, :stale, :payload
                            )
                            """)
                    .param("capturedAt", capturedAt)
                    .param("sourceId", sourceId)
                    .param("regimeLabel", regimeLabel)
                    .param("stale", stale)
                    .param("payload", payloadJson)
                    .update();
        } catch (Exception ex) {
            log.warn("Non-blocking macro snapshot persistence failed: {}", ex.getMessage());
        }
    }

    public void recordDataSourceHealth(
            String domain,
            String sourceId,
            String eventType,
            Boolean healthy,
            Long latencyMs,
            String message
    ) {
        JdbcClient db = jdbc();
        if (db == null) {
            return;
        }
        try {
            db.sql("""
                            INSERT INTO t_datasource_health_log (
                                domain, source_id, event_type, healthy, latency_ms, message, checked_at_utc_ms
                            ) VALUES (
                                :domain, :sourceId, :eventType, :healthy, :latencyMs, :message, :checkedAt
                            )
                            """)
                    .param("domain", truncate(nonBlank(domain, "UNKNOWN"), 24))
                    .param("sourceId", truncate(nonBlank(sourceId, "unknown"), 64))
                    .param("eventType", truncate(nonBlank(eventType, "HEALTH_CHECK"), 32))
                    .param("healthy", healthy)
                    .param("latencyMs", latencyMs)
                    .param("message", truncateNullable(message, 1024))
                    .param("checkedAt", System.currentTimeMillis())
                    .update();
        } catch (Exception ex) {
            log.warn("Non-blocking datasource health log persistence failed: {}", ex.getMessage());
        }
    }

    public int persistTriggeredAlerts(Collection<AlertSignal> alerts) {
        JdbcClient db = jdbc();
        if (db == null || alerts == null || alerts.isEmpty()) {
            return 0;
        }
        List<AlertSignal> valid = alerts.stream()
                .filter(a -> a != null && a.alertId() != null && !a.alertId().isBlank())
                .toList();
        if (valid.isEmpty()) {
            return 0;
        }
        try {
            tx().executeWithoutResult(status -> {
                for (AlertSignal sig : valid) {
                    db.sql("""
                                    INSERT INTO t_alert_event (
                                        alert_id, symbol, timeframe, alert_type, category, severity,
                                        direction, price, alpharsix, aligned, title, detail, triggered_utc_ms
                                    ) VALUES (
                                        :id, :symbol, :timeframe, :alertType, :category, :severity,
                                        :direction, :price, :alpharsix, :aligned, :title, :detail, :triggeredAt
                                    )
                                    ON CONFLICT (alert_id) DO NOTHING
                                    """)
                            .param("id", truncate(sig.alertId(), 128))
                            .param("symbol", truncate(nonBlank(sig.symbol(), "UNKNOWN"), 24))
                            .param("timeframe", truncate(sig.timeframe() != null ? sig.timeframe().name() : "UNKNOWN", 16))
                            .param("alertType", truncate(nonBlank(sig.alertType(), "ALERT"), 64))
                            .param("category", truncateNullable(sig.category(), 32))
                            .param("severity", truncateNullable(sig.severity(), 16))
                            .param("direction", truncateNullable(sig.direction() != null ? sig.direction().name() : null, 16))
                            .param("price", Double.isFinite(sig.triggerPrice()) ? sig.triggerPrice() : null)
                            .param("alpharsix", truncateNullable(sig.alpharsixContext() != null ? sig.alpharsixContext().name() : null, 32))
                            .param("aligned", sig.alpharsixAligned())
                            .param("title", truncateNullable(sig.title(), 256))
                            .param("detail", truncateNullable(sig.message(), 2048))
                            .param("triggeredAt", sig.utcTimestampMs() > 0 ? sig.utcTimestampMs() : System.currentTimeMillis())
                            .update();
                }
            });
            return valid.size();
        } catch (Exception ex) {
            log.warn("Non-blocking alert event persistence failed: {}", ex.getMessage());
            return 0;
        }
    }

    public void updateAlertAckStates(Map<String, CustomAlertService.AlertLifecycleState> states) {
        JdbcClient db = jdbc();
        if (db == null || states == null || states.isEmpty()) {
            return;
        }
        try {
            tx().executeWithoutResult(status -> {
                for (CustomAlertService.AlertLifecycleState state : states.values()) {
                    if (state == null || state.alertId() == null || state.alertId().isBlank()) {
                        continue;
                    }
                    db.sql("""
                                    UPDATE t_alert_event
                                    SET ack_status = :status,
                                        ack_note = :note,
                                        ack_updated_utc_ms = :updatedAt
                                    WHERE alert_id = :id
                                    """)
                            .param("id", truncate(state.alertId(), 128))
                            .param("status", truncate(nonBlank(state.status(), "ACKNOWLEDGED"), 24))
                            .param("note", truncateNullable(state.note(), 1024))
                            .param("updatedAt", state.updatedAtUtcMs() > 0 ? state.updatedAtUtcMs() : System.currentTimeMillis())
                            .update();
                }
            });
        } catch (Exception ex) {
            log.warn("Non-blocking alert ack persistence failed: {}", ex.getMessage());
        }
    }

    private JdbcClient jdbc() {
        return jdbcClientProvider != null ? jdbcClientProvider.getIfAvailable() : null;
    }

    private TransactionOperations tx() {
        TransactionOperations ops = txProvider != null ? txProvider.getIfAvailable() : null;
        return ops != null ? ops : TransactionOperations.withoutTransaction();
    }

    private static String firstString(Map<String, Object> map, String... keys) {
        for (String k : keys) {
            Object v = map.get(k);
            if (v instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return "";
    }

    private static String nonBlank(String value, String fallback) {
        return value != null && !value.isBlank() ? value.trim() : fallback;
    }

    private static String nullToEmpty(String value) {
        return value != null ? value.trim() : "";
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) return "";
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static String truncateNullable(String value, int maxLen) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }
}
