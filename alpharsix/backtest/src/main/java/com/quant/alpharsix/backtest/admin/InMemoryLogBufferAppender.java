package com.quant.alpharsix.backtest.admin;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * In-memory bounded ring-buffer Logback Appender (F9) so the Admin Portal SystemView
 * can inspect live WARN/ERROR/INFO logs directly without SSHing into container stdout.
 */
public final class InMemoryLogBufferAppender extends AppenderBase<ILoggingEvent> {
    private static final int MAX_ENTRIES = 600;
    private static final Deque<Map<String, Object>> RING = new ArrayDeque<>(MAX_ENTRIES);

    @Override
    protected void append(ILoggingEvent event) {
        if (event == null) return;
        String msg = event.getFormattedMessage();
        if (event.getThrowableProxy() != null) {
            String trace = ThrowableProxyUtil.asString(event.getThrowableProxy());
            if (trace != null && !trace.isBlank()) {
                msg = msg + "\n" + (trace.length() > 800 ? trace.substring(0, 800) + "..." : trace);
            }
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ts", event.getTimeStamp());
        entry.put("level", event.getLevel() != null ? event.getLevel().levelStr : "INFO");
        entry.put("thread", event.getThreadName());
        entry.put("logger", shortenLogger(event.getLoggerName()));
        entry.put("message", msg);

        synchronized (RING) {
            if (RING.size() >= MAX_ENTRIES) {
                RING.pollFirst();
            }
            RING.addLast(entry);
        }
    }

    public static List<Map<String, Object>> queryLogs(String levelFilter, String keyword, int limit) {
        int cap = Math.max(10, Math.min(MAX_ENTRIES, limit <= 0 ? 200 : limit));
        String lvl = levelFilter == null ? "ALL" : levelFilter.trim().toUpperCase(Locale.ROOT);
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> snapshot;
        synchronized (RING) {
            snapshot = new ArrayList<>(RING);
        }
        List<Map<String, Object>> out = new ArrayList<>(Math.min(cap, snapshot.size()));
        for (int i = snapshot.size() - 1; i >= 0 && out.size() < cap; i--) {
            Map<String, Object> row = snapshot.get(i);
            String rowLvl = String.valueOf(row.getOrDefault("level", "INFO"));
            if (!"ALL".equals(lvl) && !lvl.equals(rowLvl)) {
                if ("WARN+".equals(lvl)) {
                    if (!"WARN".equals(rowLvl) && !"ERROR".equals(rowLvl)) continue;
                } else {
                    continue;
                }
            }
            if (!kw.isEmpty()) {
                String hay = (row.get("logger") + " " + row.get("message") + " " + row.get("thread")).toLowerCase(Locale.ROOT);
                if (!hay.contains(kw)) continue;
            }
            out.add(row);
        }
        return out;
    }

    public static Map<String, Long> levelCounts() {
        long info = 0, warn = 0, error = 0;
        synchronized (RING) {
            for (Map<String, Object> row : RING) {
                String lvl = String.valueOf(row.getOrDefault("level", "INFO"));
                if ("ERROR".equals(lvl)) error++;
                else if ("WARN".equals(lvl)) warn++;
                else info++;
            }
        }
        return Map.of("INFO", info, "WARN", warn, "ERROR", error, "TOTAL", info + warn + error);
    }

    private static String shortenLogger(String name) {
        if (name == null || name.length() <= 36) return name == null ? "" : name;
        int lastDot = name.lastIndexOf('.');
        return lastDot > 0 ? "..." + name.substring(Math.max(0, lastDot - 12)) : name;
    }
}
