package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Manages chart review annotations persisted to output/chart_notes.json (F7).
 */
public final class ChartNotesService {
    private static final Logger log = LoggerFactory.getLogger(ChartNotesService.class);
    private static final int MAX_NOTES = 1000;
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();

    private final Path notesPath;
    private final Object lock = new Object();
    private boolean notesCorrupt;

    public ChartNotesService(Path outputDir) {
        this.notesPath = outputDir.resolve("chart_notes.json");
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChartNote(
            String id,
            String symbol,
            String timeframe,
            long barUtcMs,
            double price,
            String tag,
            String content,
            long createdAtUtcMs
    ) {}

    public List<ChartNote> listNotes(String symbolFilter, String tfFilter) {
        synchronized (lock) {
            List<ChartNote> all = loadLocked();
            String sym = symbolFilter == null ? "" : symbolFilter.trim().toUpperCase(Locale.ROOT);
            String tf = tfFilter == null ? "" : tfFilter.trim().toUpperCase(Locale.ROOT);
            return all.stream()
                    .filter(n -> sym.isEmpty() || sym.equalsIgnoreCase(n.symbol()))
                    .filter(n -> tf.isEmpty() || tf.equalsIgnoreCase(n.timeframe()))
                    .toList();
        }
    }

    public ChartNote addNote(String symbol, String timeframe, long barUtcMs, double price, String tag, String content) throws IOException {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("品种 symbol 不能为空");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("复盘标注内容不能为空");
        }
        String normSym = symbol.trim().toUpperCase(Locale.ROOT);
        String normTf = (timeframe == null || timeframe.isBlank()) ? "H1" : timeframe.trim().toUpperCase(Locale.ROOT);
        String normTag = (tag == null || tag.isBlank()) ? "复盘标注" : tag.trim();
        long ts = barUtcMs > 0 ? barUtcMs : System.currentTimeMillis();
        ChartNote note = new ChartNote(
                "note_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10),
                normSym,
                normTf,
                ts,
                Double.isFinite(price) ? price : 0.0,
                normTag,
                content.trim(),
                System.currentTimeMillis()
        );
        synchronized (lock) {
            List<ChartNote> all = loadLocked();
            all.add(0, note);
            if (all.size() > MAX_NOTES) {
                all = new ArrayList<>(all.subList(0, MAX_NOTES));
            }
            saveLocked(all);
        }
        return note;
    }

    public boolean deleteNote(String id) throws IOException {
        if (id == null || id.isBlank()) return false;
        synchronized (lock) {
            List<ChartNote> all = loadLocked();
            boolean removed = all.removeIf(n -> id.trim().equals(n.id()));
            if (removed) {
                saveLocked(all);
            }
            return removed;
        }
    }

    private List<ChartNote> loadLocked() {
        notesCorrupt = false;
        if (!Files.exists(notesPath)) return new ArrayList<>();
        try {
            List<ChartNote> list = JSON.readValue(notesPath.toFile(), new TypeReference<>() {});
            if (list == null) {
                markNotesCorrupt("parsed notes were empty");
                return new ArrayList<>();
            }
            return new ArrayList<>(list);
        } catch (Exception ex) {
            markNotesCorrupt(ex.getMessage());
            return new ArrayList<>();
        }
    }

    private void markNotesCorrupt(String reason) {
        notesCorrupt = true;
        Path backup = CorruptFileBackup.backupOnceQuietly(notesPath);
        String hint = backup != null ? (" (backup: " + backup.getFileName() + ")") : "";
        log.error("Failed to parse {}{}; keeping the original file: {}", notesPath, hint, reason);
    }

    private void saveLocked(List<ChartNote> list) throws IOException {
        if (notesCorrupt) {
            throw new IOException("Chart notes file is corrupt; repair " + notesPath
                    + " before saving so the original file is not overwritten");
        }
        if (notesPath.getParent() != null) Files.createDirectories(notesPath.getParent());
        Path tmp = notesPath.getParent().resolve("." + notesPath.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, JSON.writeValueAsString(list), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, notesPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, notesPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
