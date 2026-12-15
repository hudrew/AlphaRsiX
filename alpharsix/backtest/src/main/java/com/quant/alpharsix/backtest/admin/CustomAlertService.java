package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.common.util.AtomicFileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Manages user-defined custom price / alignment / alpharsix condition alerts (config/custom-alerts.yaml)
 * and live alert acknowledgment/dismissal lifecycle state (output/alert_states.json).
 */
public final class CustomAlertService {
    private static final Logger log = LoggerFactory.getLogger(CustomAlertService.class);
    private static final Set<String> VALID_CONDITIONS = Set.of(
            "PRICE_ABOVE", "PRICE_BELOW", "ALIGNMENT_ABOVE", "ALIGNMENT_BELOW", "ALPHARSIX_ENTER", "HALT_EXIT"
    );
    private static final Set<String> VALID_ACK_STATUSES = Set.of("ACTIVE", "ACKNOWLEDGED", "DISMISSED");
    private static final int MAX_TRIGGERED_HISTORY = 200;
    private static final int MAX_ALERT_STATES = 1500;

    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();
    private static final ObjectMapper YAML = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml();

    private final Path rulesYamlPath;
    private final Path statesJsonPath;
    private final Path triggeredJsonPath;
    private final Object lock = new Object();
    private final Map<String, HaltObservation> lastHaltBySymbol = new HashMap<>();
    private volatile String lastLoadWarning = "";
    private volatile Consumer<List<CustomAlertRule>> onRulesChanged;

    private record HaltObservation(long timestamp, boolean active) {}

    public CustomAlertService(Path rulesYamlPath, Path outputDir) {
        this.rulesYamlPath = rulesYamlPath;
        this.statesJsonPath = outputDir.resolve("alert_states.json");
        this.triggeredJsonPath = outputDir.resolve("custom_alerts_triggered.json");
    }

    public String getLastLoadWarning() {
        return lastLoadWarning;
    }

    public void setOnRulesChanged(Consumer<List<CustomAlertRule>> listener) {
        this.onRulesChanged = listener;
    }

    public void replaceRules(List<CustomAlertRule> rules, boolean persistToDisk) throws IOException {
        synchronized (lock) {
            List<CustomAlertRule> normalized = new ArrayList<>();
            if (rules != null) {
                for (CustomAlertRule r : rules) {
                    if (r == null) continue;
                    r.validateAndNormalize();
                    normalized.add(r);
                }
            }
            if (persistToDisk) {
                saveRulesLocked(normalized, false);
            }
            this.lastLoadWarning = "";
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class CustomAlertRule {
        private String id = "";
        private String symbol = "XAUUSD";
        private String conditionType = "PRICE_ABOVE";
        private double threshold = 0.0;
        private String targetAlpharsix = "";
        private String timeframe = "H1";
        private String severity = "HIGH";
        private String note = "";
        private boolean oneShot = true;
        private boolean enabled = true;
        private int cooldownSec = 300;
        private long createdAtUtcMs = 0L;
        private long lastTriggeredUtcMs = 0L;
        private int triggerCount = 0;

        public String getId() { return id; }
        public void setId(String id) { this.id = id == null ? "" : id.trim(); }
        public String getSymbol() { return symbol; }
        public void setSymbol(String symbol) { this.symbol = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT); }
        public String getConditionType() { return conditionType; }
        public void setConditionType(String conditionType) { this.conditionType = conditionType == null ? "" : conditionType.trim().toUpperCase(Locale.ROOT); }
        public double getThreshold() { return threshold; }
        public void setThreshold(double threshold) { this.threshold = threshold; }
        public String getTargetAlpharsix() { return targetAlpharsix; }
        public void setTargetAlpharsix(String targetAlpharsix) { this.targetAlpharsix = targetAlpharsix == null ? "" : targetAlpharsix.trim().toUpperCase(Locale.ROOT); }
        public String getTimeframe() { return timeframe; }
        public void setTimeframe(String timeframe) { this.timeframe = timeframe == null || timeframe.isBlank() ? "H1" : timeframe.trim().toUpperCase(Locale.ROOT); }
        public String getSeverity() { return severity; }
        public void setSeverity(String severity) {
            if (severity == null || severity.isBlank()) {
                this.severity = "HIGH";
            } else {
                String n = severity.trim().toUpperCase(Locale.ROOT);
                this.severity = ("HIGH".equals(n) || "MEDIUM".equals(n)) ? n : "INFO";
            }
        }
        public String getNote() { return note; }
        public void setNote(String note) { this.note = note == null ? "" : note.trim(); }
        public boolean isOneShot() { return oneShot; }
        public void setOneShot(boolean oneShot) { this.oneShot = oneShot; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getCooldownSec() { return cooldownSec; }
        public void setCooldownSec(int cooldownSec) { this.cooldownSec = Math.max(0, cooldownSec); }
        public long getCreatedAtUtcMs() { return createdAtUtcMs; }
        public void setCreatedAtUtcMs(long createdAtUtcMs) { this.createdAtUtcMs = createdAtUtcMs; }
        public long getLastTriggeredUtcMs() { return lastTriggeredUtcMs; }
        public void setLastTriggeredUtcMs(long lastTriggeredUtcMs) { this.lastTriggeredUtcMs = lastTriggeredUtcMs; }
        public int getTriggerCount() { return triggerCount; }
        public void setTriggerCount(int triggerCount) { this.triggerCount = Math.max(0, triggerCount); }

        public void validateAndNormalize() {
            if (symbol == null || symbol.isBlank()) {
                throw new IllegalArgumentException("预警品种 symbol 不能为空");
            }
            symbol = symbol.trim().toUpperCase(Locale.ROOT);
            conditionType = conditionType == null ? "" : conditionType.trim().toUpperCase(Locale.ROOT);
            if (!VALID_CONDITIONS.contains(conditionType)) {
                throw new IllegalArgumentException("不支持的条件类型: " + conditionType + "（支持: " + VALID_CONDITIONS + "）");
            }
            if (("PRICE_ABOVE".equals(conditionType) || "PRICE_BELOW".equals(conditionType))
                    && (!Double.isFinite(threshold) || threshold <= 0.0)) {
                throw new IllegalArgumentException("价格预警阈值必须大于 0");
            }
            if (("ALIGNMENT_ABOVE".equals(conditionType) || "ALIGNMENT_BELOW".equals(conditionType))
                    && (!Double.isFinite(threshold) || threshold < -100.0 || threshold > 100.0)) {
                throw new IllegalArgumentException("共振评分阈值必须在 -100 ~ +100 之间");
            }
            if ("HALT_EXIT".equals(conditionType)) {
                timeframe = Timeframe.MICRO.name();
            }
            if ("ALPHARSIX_ENTER".equals(conditionType)) {
                if (targetAlpharsix == null || targetAlpharsix.isBlank()) {
                    throw new IllegalArgumentException("状态切入预警必须指定 targetAlpharsix");
                }
                try {
                    MarketAlpharsix.valueOf(targetAlpharsix);
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("无效的目标状态: " + targetAlpharsix);
                }
            }
            if (timeframe == null || timeframe.isBlank()) {
                timeframe = "H1";
            } else {
                timeframe = timeframe.trim().toUpperCase(Locale.ROOT);
                if ("M1".equals(timeframe)) timeframe = "MICRO";
            }
            if (id == null || id.isBlank()) {
                id = "ca_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            }
            if (createdAtUtcMs <= 0L) {
                createdAtUtcMs = System.currentTimeMillis();
            }
            setSeverity(severity);
            cooldownSec = Math.max(0, cooldownSec);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class RulesWrapper {
        private List<CustomAlertRule> rules = new ArrayList<>();
        public List<CustomAlertRule> getRules() { return rules == null ? new ArrayList<>() : rules; }
        public void setRules(List<CustomAlertRule> rules) { this.rules = rules == null ? new ArrayList<>() : new ArrayList<>(rules); }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AlertLifecycleState(
            String alertId,
            String status,
            String note,
            long updatedAtUtcMs
    ) {}

    public List<CustomAlertRule> listRules() {
        synchronized (lock) {
            return loadRulesLocked();
        }
    }

    public CustomAlertRule createRule(CustomAlertRule rule) throws IOException {
        if (rule == null) throw new IllegalArgumentException("自定义预警规则不能为空");
        synchronized (lock) {
            rule.setId("");
            rule.setCreatedAtUtcMs(System.currentTimeMillis());
            rule.setLastTriggeredUtcMs(0L);
            rule.setTriggerCount(0);
            rule.validateAndNormalize();
            List<CustomAlertRule> list = loadRulesLocked();
            list.add(0, rule);
            saveRulesLocked(list);
            return rule;
        }
    }

    public CustomAlertRule updateRule(String id, CustomAlertRule updated) throws IOException {
        if (id == null || id.isBlank() || updated == null) {
            throw new IllegalArgumentException("规则 ID 和内容不能为空");
        }
        synchronized (lock) {
            List<CustomAlertRule> list = loadRulesLocked();
            int idx = -1;
            for (int i = 0; i < list.size(); i++) {
                if (id.trim().equals(list.get(i).getId())) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                throw new IllegalArgumentException("自定义预警规则不存在: " + id);
            }
            CustomAlertRule existing = list.get(idx);
            updated.setId(existing.getId());
            if (updated.getCreatedAtUtcMs() <= 0L) {
                updated.setCreatedAtUtcMs(existing.getCreatedAtUtcMs());
            }
            if (updated.getLastTriggeredUtcMs() <= 0L) {
                updated.setLastTriggeredUtcMs(existing.getLastTriggeredUtcMs());
            }
            if (updated.getTriggerCount() == 0 && existing.getTriggerCount() > 0) {
                updated.setTriggerCount(existing.getTriggerCount());
            }
            updated.validateAndNormalize();
            list.set(idx, updated);
            saveRulesLocked(list);
            return updated;
        }
    }

    public boolean deleteRule(String id) throws IOException {
        if (id == null || id.isBlank()) return false;
        synchronized (lock) {
            List<CustomAlertRule> list = loadRulesLocked();
            boolean removed = list.removeIf(r -> id.trim().equals(r.getId()));
            if (removed) {
                saveRulesLocked(list);
            }
            return removed;
        }
    }

    /**
     * Evaluates all enabled custom alert rules against the latest multi-timeframe snapshots.
     * Persists updated trigger timestamps/oneShot deactivation and recent triggered alert history.
     */
    public List<AlertSignal> evaluateAgainstSnapshots(Map<String, MultiTimeframeSnapshot> latestBySymbol) {
        if (latestBySymbol == null || latestBySymbol.isEmpty()) {
            return List.of();
        }
        synchronized (lock) {
            List<CustomAlertRule> rules = loadRulesLocked();
            Set<String> monitoredExits = new HashSet<>();
            for (CustomAlertRule rule : rules) {
                if (rule.isEnabled() && "HALT_EXIT".equals(rule.getConditionType())) monitoredExits.add(rule.getSymbol());
            }
            lastHaltBySymbol.keySet().retainAll(monitoredExits);
            Set<String> resumedSymbols = new HashSet<>();
            for (String symbol : monitoredExits) {
                MultiTimeframeSnapshot snapshot = latestBySymbol.get(symbol);
                if (snapshot == null || snapshot.utcTimestampMs() <= 0) continue;
                HaltObservation previous = lastHaltBySymbol.get(symbol);
                if (previous != null && snapshot.utcTimestampMs() <= previous.timestamp()) continue;
                lastHaltBySymbol.put(symbol, new HaltObservation(snapshot.utcTimestampMs(), snapshot.executionHaltActive()));
                if (previous != null && previous.active() && !snapshot.executionHaltActive()) {
                    resumedSymbols.add(symbol);
                }
            }
            if (rules.isEmpty()) return List.of();

            List<AlertSignal> fired = new ArrayList<>();
            boolean dirty = false;
            long nowMs = System.currentTimeMillis();

            for (CustomAlertRule rule : rules) {
                if (!rule.isEnabled()) continue;
                MultiTimeframeSnapshot snap = latestBySymbol.get(rule.getSymbol());
                if (snap == null) continue;

                long ts = snap.utcTimestampMs() > 0 ? snap.utcTimestampMs() : nowMs;
                if (rule.getLastTriggeredUtcMs() > 0 && (nowMs - rule.getLastTriggeredUtcMs()) < rule.getCooldownSec() * 1000L) {
                    continue;
                }

                Timeframe tf = parseTimeframe(rule.getTimeframe());
                TimeframeAlpharsixState tfState = snap.states() != null ? snap.states().get(tf) : null;
                MarketAlpharsix curAlpharsix = tfState != null ? tfState.alpharsix() : MarketAlpharsix.NORMAL_MOMENTUM;
                boolean isHaltRule = "ALPHARSIX_ENTER".equals(rule.getConditionType()) && "HALT".equals(rule.getTargetAlpharsix());
                if (snap.executionHaltActive() && !isHaltRule) {
                    continue;
                }

                boolean matched = false;
                MarketDirection dir = MarketDirection.NEUTRAL;
                String title = "";
                String msg = "";
                double price = snap.latestMid();

                switch (rule.getConditionType()) {
                    case "PRICE_ABOVE" -> {
                        if (Double.isFinite(price) && price >= rule.getThreshold()) {
                            matched = true;
                            dir = MarketDirection.BULLISH;
                            title = rule.getSymbol() + " 价格上破自定义预警位 " + fmtNum(rule.getThreshold());
                            msg = String.format(Locale.US, "现价 %s >= 设定预警位 %s%s",
                                    fmtNum(price), fmtNum(rule.getThreshold()), formatNote(rule.getNote()));
                        }
                    }
                    case "PRICE_BELOW" -> {
                        if (Double.isFinite(price) && price <= rule.getThreshold()) {
                            matched = true;
                            dir = MarketDirection.BEARISH;
                            title = rule.getSymbol() + " 价格跌破自定义预警位 " + fmtNum(rule.getThreshold());
                            msg = String.format(Locale.US, "现价 %s <= 设定预警位 %s%s",
                                    fmtNum(price), fmtNum(rule.getThreshold()), formatNote(rule.getNote()));
                        }
                    }
                    case "ALIGNMENT_ABOVE" -> {
                        if (snap.overallAlignmentScore() >= rule.getThreshold()) {
                            matched = true;
                            dir = MarketDirection.BULLISH;
                            title = rule.getSymbol() + " 多周期多头共振达标 (+" + snap.overallAlignmentScore() + ")";
                            msg = String.format(Locale.US, "8周期共振评分 %+d >= 阈值 %.0f，%s%s",
                                    snap.overallAlignmentScore(), rule.getThreshold(), snap.summaryBadge(), formatNote(rule.getNote()));
                        }
                    }
                    case "ALIGNMENT_BELOW" -> {
                        if (snap.overallAlignmentScore() <= rule.getThreshold()) {
                            matched = true;
                            dir = MarketDirection.BEARISH;
                            title = rule.getSymbol() + " 多周期空头共振达标 (" + snap.overallAlignmentScore() + ")";
                            msg = String.format(Locale.US, "8周期共振评分 %+d <= 阈值 %.0f，%s%s",
                                    snap.overallAlignmentScore(), rule.getThreshold(), snap.summaryBadge(), formatNote(rule.getNote()));
                        }
                    }
                    case "HALT_EXIT" -> {
                        if (resumedSymbols.contains(rule.getSymbol())) {
                            matched = true;
                            title = rule.getSymbol() + " 解除执行熔断";
                            msg = "执行熔断已解除，现价 " + fmtNum(price) + formatNote(rule.getNote());
                        }
                    }
                    case "ALPHARSIX_ENTER" -> {
                        if (tfState != null && rule.getTargetAlpharsix().equals(tfState.alpharsix().name())) {
                            matched = true;
                            dir = tfState.direction();
                            title = rule.getSymbol() + " " + (tf == Timeframe.MICRO ? "M1" : tf.name()) + " 进入 " + rule.getTargetAlpharsix();
                            msg = String.format(Locale.US, "当前置信度 %.0f%%，现价 %s%s",
                                    tfState.confidence() * 100.0, fmtNum(price), formatNote(rule.getNote()));
                        }
                    }
                    default -> {
                    }
                }

                if (matched) {
                    String alertId = "CUSTOM_" + rule.getId() + "_" + ts;
                    AlertSignal sig = new AlertSignal(
                            alertId,
                            rule.getSymbol(),
                            tf,
                            ts,
                            "CUSTOM_" + rule.getConditionType(),
                            "CUSTOM_ALERT",
                            rule.getSeverity(),
                            dir,
                            Double.isFinite(price) ? price : rule.getThreshold(),
                            curAlpharsix,
                            true,
                            title,
                            msg
                    );
                    fired.add(sig);
                    rule.setLastTriggeredUtcMs(nowMs);
                    rule.setTriggerCount(rule.getTriggerCount() + 1);
                    if (rule.isOneShot()) {
                        rule.setEnabled(false);
                    }
                    dirty = true;
                }
            }

            if (dirty) {
                try {
                    saveRulesLocked(rules, true);
                } catch (IOException ex) {
                    log.warn("Failed to persist custom alert trigger state: {}", ex.getMessage());
                }
            }
            if (!fired.isEmpty()) {
                appendTriggeredHistoryLocked(fired);
            }
            return fired;
        }
    }

    public List<AlertSignal> listRecentTriggered() {
        synchronized (lock) {
            return loadTriggeredLocked();
        }
    }

    public Map<String, AlertLifecycleState> getAlertStates() {
        synchronized (lock) {
            return loadStatesLocked();
        }
    }

    public Map<String, AlertLifecycleState> updateAlertStates(List<String> alertIds, String status, String note) throws IOException {
        if (alertIds == null || alertIds.isEmpty()) {
            throw new IllegalArgumentException("alertIds 不能为空");
        }
        String normStatus = status == null || status.isBlank() ? "ACKNOWLEDGED" : status.trim().toUpperCase(Locale.ROOT);
        if (!VALID_ACK_STATUSES.contains(normStatus)) {
            throw new IllegalArgumentException("无效的状态值: " + normStatus);
        }
        long nowMs = System.currentTimeMillis();
        synchronized (lock) {
            Map<String, AlertLifecycleState> map = loadStatesLocked();
            for (String rawId : alertIds) {
                if (rawId == null || rawId.isBlank()) continue;
                String id = rawId.trim();
                if ("ACTIVE".equals(normStatus) && (note == null || note.isBlank())) {
                    map.remove(id);
                } else {
                    AlertLifecycleState prev = map.get(id);
                    String mergedNote = note != null ? note.trim() : (prev != null ? prev.note() : "");
                    map.put(id, new AlertLifecycleState(id, normStatus, mergedNote, nowMs));
                }
            }
            if (map.size() > MAX_ALERT_STATES) {
                List<Map.Entry<String, AlertLifecycleState>> entries = new ArrayList<>(map.entrySet());
                entries.sort((a, b) -> Long.compare(b.getValue().updatedAtUtcMs(), a.getValue().updatedAtUtcMs()));
                Map<String, AlertLifecycleState> trimmed = new LinkedHashMap<>();
                for (int i = 0; i < Math.min(MAX_ALERT_STATES, entries.size()); i++) {
                    trimmed.put(entries.get(i).getKey(), entries.get(i).getValue());
                }
                map = trimmed;
            }
            saveStatesLocked(map);
            return map;
        }
    }

    private List<CustomAlertRule> loadRulesLocked() {
        if (rulesYamlPath == null || !Files.exists(rulesYamlPath)) {
            this.lastLoadWarning = "";
            return new ArrayList<>();
        }
        try {
            String raw = Files.readString(rulesYamlPath, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                this.lastLoadWarning = "";
                return new ArrayList<>();
            }
            RulesWrapper wrapper = YAML.readValue(raw, RulesWrapper.class);
            this.lastLoadWarning = "";
            return wrapper != null ? new ArrayList<>(wrapper.getRules()) : new ArrayList<>();
        } catch (Exception ex) {
            Path backup = AtomicFileUtils.backupCorruptFileQuietly(rulesYamlPath);
            String hint = backup != null ? (" (backup: " + backup.getFileName() + ")") : "";
            this.lastLoadWarning = "自定义预警规则文件加载失败" + hint + ": " + ex.getMessage();
            log.error("Failed to load custom alerts from {}{}: {}", rulesYamlPath, hint, ex.getMessage());
            return new ArrayList<>();
        }
    }

    private void saveRulesLocked(List<CustomAlertRule> rules) throws IOException {
        saveRulesLocked(rules, true);
    }

    private void saveRulesLocked(List<CustomAlertRule> rules, boolean notifyListener) throws IOException {
        if (rulesYamlPath != null) {
            RulesWrapper wrapper = new RulesWrapper();
            wrapper.setRules(rules);
            String content = "# User-defined Custom Price / Alignment / Alpharsix Alerts\n"
                    + YAML.writeValueAsString(wrapper);
            AtomicFileUtils.writeStringAtomic(rulesYamlPath, content);
        }
        this.lastLoadWarning = "";
        Consumer<List<CustomAlertRule>> listener = this.onRulesChanged;
        if (notifyListener && listener != null) {
            try {
                listener.accept(new ArrayList<>(rules));
            } catch (Exception ex) {
                log.warn("Custom alert change listener failed: {}", ex.getMessage());
            }
        }
    }

    private List<AlertSignal> loadTriggeredLocked() {
        if (!Files.exists(triggeredJsonPath)) return new ArrayList<>();
        try {
            List<AlertSignal> list = JSON.readValue(triggeredJsonPath.toFile(), new TypeReference<>() {});
            return list != null ? new ArrayList<>(list) : new ArrayList<>();
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }

    private void appendTriggeredHistoryLocked(List<AlertSignal> newlyFired) {
        try {
            List<AlertSignal> all = loadTriggeredLocked();
            List<AlertSignal> merged = new ArrayList<>(newlyFired.size() + all.size());
            merged.addAll(newlyFired);
            merged.addAll(all);
            if (merged.size() > MAX_TRIGGERED_HISTORY) {
                merged = new ArrayList<>(merged.subList(0, MAX_TRIGGERED_HISTORY));
            }
            AtomicFileUtils.writeStringAtomic(triggeredJsonPath, JSON.writeValueAsString(merged));
        } catch (Exception ex) {
            log.warn("Failed to persist triggered custom alerts: {}", ex.getMessage());
        }
    }

    private Map<String, AlertLifecycleState> loadStatesLocked() {
        if (!Files.exists(statesJsonPath)) return new LinkedHashMap<>();
        try {
            Map<String, AlertLifecycleState> map = JSON.readValue(statesJsonPath.toFile(), new TypeReference<>() {});
            return map != null ? new LinkedHashMap<>(map) : new LinkedHashMap<>();
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private void saveStatesLocked(Map<String, AlertLifecycleState> map) throws IOException {
        AtomicFileUtils.writeStringAtomic(statesJsonPath, JSON.writeValueAsString(map));
    }

    private static Timeframe parseTimeframe(String tf) {
        if (tf == null || tf.isBlank() || "ALL".equalsIgnoreCase(tf)) return Timeframe.H1;
        if ("M1".equalsIgnoreCase(tf)) return Timeframe.MICRO;
        try {
            return Timeframe.valueOf(tf.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return Timeframe.H1;
        }
    }

    private static String fmtNum(double v) {
        if (!Double.isFinite(v)) return "--";
        if (Math.abs(v) >= 100) return String.format(Locale.US, "%.2f", v);
        if (Math.abs(v) >= 10) return String.format(Locale.US, "%.3f", v);
        return String.format(Locale.US, "%.5f", v);
    }

    private static String formatNote(String note) {
        return (note == null || note.isBlank()) ? "" : (" · 备注: " + note);
    }
}
