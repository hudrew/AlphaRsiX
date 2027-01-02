package com.quant.alpharsix.server.service;

import com.quant.alpharsix.backtest.admin.ChartNotesService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Durable PostgreSQL wrapper around {@link ChartNotesService} (t_chart_note),
 * keeping output/chart_notes.json as fallback/mirror.
 */
@Slf4j
@Service
public class DurableChartNotesService {
    private static final String BACKEND_PG = "POSTGRESQL";
    private static final String BACKEND_JSON = "JSON_FILE";

    private final ChartNotesService delegate;
    private final ObjectProvider<JdbcClient> jdbcClientProvider;
    private final Object seedLock = new Object();
    private volatile boolean seededFromFile = false;

    public DurableChartNotesService(
            ChartNotesService delegate,
            ObjectProvider<JdbcClient> jdbcClientProvider
    ) {
        this.delegate = delegate;
        this.jdbcClientProvider = jdbcClientProvider;
    }

    public String storageBackend() {
        return jdbc() != null ? BACKEND_PG : BACKEND_JSON;
    }

    public List<ChartNotesService.ChartNote> listNotes(String symbolFilter, String tfFilter) {
        JdbcClient db = jdbc();
        if (db == null) {
            return delegate.listNotes(symbolFilter, tfFilter);
        }
        try {
            ensureSeeded(db);
            String sym = symbolFilter == null ? "" : symbolFilter.trim().toUpperCase(Locale.ROOT);
            String tf = tfFilter == null ? "" : tfFilter.trim().toUpperCase(Locale.ROOT);
            return db.sql("""
                            SELECT note_id, symbol, timeframe, bar_utc_ms, price, tag, content, created_at_utc_ms
                            FROM t_chart_note
                            WHERE (:sym = '' OR UPPER(symbol) = :sym)
                              AND (:tf = '' OR UPPER(timeframe) = :tf)
                            ORDER BY created_at_utc_ms DESC
                            LIMIT 1000
                            """)
                    .param("sym", sym)
                    .param("tf", tf)
                    .query((rs, rowNum) -> new ChartNotesService.ChartNote(
                            rs.getString("note_id"),
                            rs.getString("symbol"),
                            rs.getString("timeframe"),
                            rs.getLong("bar_utc_ms"),
                            rs.getDouble("price"),
                            rs.getString("tag"),
                            rs.getString("content"),
                            rs.getLong("created_at_utc_ms")
                    ))
                    .list();
        } catch (Exception ex) {
            log.warn("Failed to list chart notes from PostgreSQL, falling back to JSON: {}", ex.getMessage());
            return delegate.listNotes(symbolFilter, tfFilter);
        }
    }

    public ChartNotesService.ChartNote addNote(
            String symbol,
            String timeframe,
            long barUtcMs,
            double price,
            String tag,
            String content
    ) throws IOException {
        // File write stays outside any DB transaction.
        ChartNotesService.ChartNote created = delegate.addNote(symbol, timeframe, barUtcMs, price, tag, content);
        JdbcClient db = jdbc();
        if (db != null) {
            insertNoteRow(db, created);
            this.seededFromFile = true;
        }
        return created;
    }

    public boolean deleteNote(String noteId) throws IOException {
        if (noteId == null || noteId.isBlank()) {
            return false;
        }
        String trimmed = noteId.trim();
        boolean fileDeleted = delegate.deleteNote(trimmed);
        JdbcClient db = jdbc();
        if (db == null) {
            return fileDeleted;
        }
        ensureSeeded(db);
        int affected = db.sql("DELETE FROM t_chart_note WHERE note_id = :id")
                .param("id", trimmed)
                .update();
        return affected > 0 || fileDeleted;
    }

    private JdbcClient jdbc() {
        return jdbcClientProvider != null ? jdbcClientProvider.getIfAvailable() : null;
    }

    private void ensureSeeded(JdbcClient db) {
        if (seededFromFile) {
            return;
        }
        synchronized (seedLock) {
            if (seededFromFile) {
                return;
            }
            Long existing = db.sql("SELECT COUNT(*) FROM t_chart_note").query(Long.class).single();
            if (existing != null && existing == 0L) {
                List<ChartNotesService.ChartNote> fileNotes = delegate.listNotes("", "");
                for (ChartNotesService.ChartNote note : fileNotes) {
                    insertNoteRow(db, note);
                }
                if (!fileNotes.isEmpty()) {
                    log.info("Seeded {} chart notes from JSON into PostgreSQL", fileNotes.size());
                }
            }
            seededFromFile = true;
        }
    }

    private static void insertNoteRow(JdbcClient db, ChartNotesService.ChartNote note) {
        db.sql("""
                        INSERT INTO t_chart_note (
                            note_id, symbol, timeframe, bar_utc_ms, price, tag, content, created_at_utc_ms
                        ) VALUES (
                            :id, :symbol, :timeframe, :barUtcMs, :price, :tag, :content, :createdAtUtcMs
                        )
                        ON CONFLICT (note_id) DO NOTHING
                        """)
                .param("id", note.id())
                .param("symbol", note.symbol())
                .param("timeframe", note.timeframe())
                .param("barUtcMs", note.barUtcMs())
                .param("price", note.price())
                .param("tag", note.tag())
                .param("content", note.content())
                .param("createdAtUtcMs", note.createdAtUtcMs())
                .update();
    }
}
