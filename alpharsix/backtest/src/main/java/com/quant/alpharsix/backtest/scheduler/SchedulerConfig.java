package com.quant.alpharsix.backtest.scheduler;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import org.quartz.CronExpression;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Externalized configuration for the lightweight Quartz embedded job scheduler
 * (config/scheduler-default.yaml).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class SchedulerConfig {
    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private LiveMarketSyncConfig liveMarketSync = new LiveMarketSyncConfig();
    private SessionBriefingScheduleConfig sessionBriefing = new SessionBriefingScheduleConfig();

    public LiveMarketSyncConfig getLiveMarketSync() {
        if (liveMarketSync == null) {
            liveMarketSync = new LiveMarketSyncConfig();
        }
        return liveMarketSync;
    }

    public void setLiveMarketSync(LiveMarketSyncConfig liveMarketSync) {
        this.liveMarketSync = liveMarketSync == null ? new LiveMarketSyncConfig() : liveMarketSync;
    }

    public SessionBriefingScheduleConfig getSessionBriefing() {
        if (sessionBriefing == null) {
            sessionBriefing = new SessionBriefingScheduleConfig();
        }
        return sessionBriefing;
    }

    public void setSessionBriefing(SessionBriefingScheduleConfig sessionBriefing) {
        this.sessionBriefing = sessionBriefing == null ? new SessionBriefingScheduleConfig() : sessionBriefing;
    }

    public static SchedulerConfig defaultsDisabled() {
        SchedulerConfig cfg = new SchedulerConfig();
        cfg.getLiveMarketSync().setEnabled(false);
        return cfg;
    }

    public static SchedulerConfig defaultsEnabled() {
        SchedulerConfig cfg = new SchedulerConfig();
        cfg.getLiveMarketSync().setEnabled(true);
        return cfg;
    }

    public static SchedulerConfig loadYamlOrDefault(Path path) throws IOException {
        if (path == null || !Files.exists(path)) {
            return defaultsDisabled();
        }
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return defaultsDisabled();
        }
        SchedulerConfig cfg = YAML_MAPPER.readValue(raw, SchedulerConfig.class);
        if (cfg == null) {
            return defaultsDisabled();
        }
        cfg.validateAndNormalize();
        return cfg;
    }

    public static void saveYamlAtomic(Path path, SchedulerConfig config) throws IOException {
        config.validateAndNormalize();
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        String yaml = "# Lightweight Embedded Job Scheduler Configuration (Quartz 2.5.0 + RAMJobStore)\n"
                + YAML_MAPPER.writeValueAsString(config);
        Path tmp = path.getParent().resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, yaml, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void validateAndNormalize() {
        LiveMarketSyncConfig sync = getLiveMarketSync();
        if (sync.getIntervalSec() < 1 || sync.getIntervalSec() > 86400) {
            throw new IllegalArgumentException("intervalSec 必须在 1 ~ 86400 秒之间");
        }
        if (sync.getStartupDelaySec() < 0 || sync.getStartupDelaySec() > 3600) {
            throw new IllegalArgumentException("startupDelaySec 必须在 0 ~ 3600 秒之间");
        }
        if (sync.getTotalMinutes() < 120 || sync.getTotalMinutes() > 1440) {
            throw new IllegalArgumentException("totalMinutes 必须在 120 ~ 1440 分钟之间");
        }
        if (sync.getWarmupCacheSec() < 0 || sync.getWarmupCacheSec() > 86400) {
            throw new IllegalArgumentException("warmupCacheSec 必须在 0 ~ 86400 秒之间");
        }
        if (sync.getThreads() < 1 || sync.getThreads() > 8) {
            throw new IllegalArgumentException("threads 必须在 1 ~ 8 之间");
        }

        String cron = sync.getCronExpression() == null ? "" : sync.getCronExpression().trim();
        sync.setCronExpression(cron);
        if (!cron.isEmpty() && !CronExpression.isValidExpression(cron)) {
            throw new IllegalArgumentException("无效的 Quartz Cron 表达式: " + cron + "（示例: 0 * * * * ?）");
        }

        List<String> normalizedSymbols = new ArrayList<>();
        if (sync.getSymbols() != null) {
            for (String s : sync.getSymbols()) {
                if (s != null && !s.isBlank()) {
                    String up = s.trim().toUpperCase(Locale.ROOT);
                    if (!normalizedSymbols.contains(up)) {
                        normalizedSymbols.add(up);
                    }
                }
            }
        }
        if (normalizedSymbols.isEmpty()) {
            normalizedSymbols.addAll(List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY"));
        }
        sync.setSymbols(normalizedSymbols);

        String aiMode = sync.getAiMode() == null || sync.getAiMode().isBlank()
                ? "mock" : sync.getAiMode().trim().toLowerCase(Locale.ROOT);
        sync.setAiMode(aiMode);

        // Validate & normalize automated 3-session briefing schedule
        SessionBriefingScheduleConfig brief = getSessionBriefing();
        String tz = (brief.getTimezone() == null || brief.getTimezone().isBlank()) ? "Asia/Shanghai" : brief.getTimezone().trim();
        brief.setTimezone(tz);
        validateBriefingCron("asiaCron", brief.getAsiaCron(), "0 30 8 * * ?");
        validateBriefingCron("londonCron", brief.getLondonCron(), "0 30 14 * * ?");
        validateBriefingCron("newYorkCron", brief.getNewYorkCron(), "0 0 20 * * ?");
        if (brief.getAsiaCron() == null || brief.getAsiaCron().isBlank()) brief.setAsiaCron("0 30 8 * * ?");
        if (brief.getLondonCron() == null || brief.getLondonCron().isBlank()) brief.setLondonCron("0 30 14 * * ?");
        if (brief.getNewYorkCron() == null || brief.getNewYorkCron().isBlank()) brief.setNewYorkCron("0 0 20 * * ?");

        List<String> briefSyms = new ArrayList<>();
        if (brief.getSymbols() != null) {
            for (String s : brief.getSymbols()) {
                if (s != null && !s.isBlank()) {
                    String up = s.trim().toUpperCase(Locale.ROOT);
                    if (!briefSyms.contains(up)) {
                        briefSyms.add(up);
                    }
                }
            }
        }
        if (briefSyms.isEmpty()) {
            briefSyms.add("XAUUSD");
        }
        brief.setSymbols(briefSyms);
    }

    private static void validateBriefingCron(String field, String expr, String fallback) {
        String val = (expr == null || expr.isBlank()) ? fallback : expr.trim();
        if (!CronExpression.isValidExpression(val)) {
            throw new IllegalArgumentException("无效的三盘前瞻 Cron 表达式 (" + field + "): " + val);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class SessionBriefingScheduleConfig {
        private boolean enabled = true;
        private boolean pushWebhook = true;
        private String timezone = "Asia/Shanghai";
        private String asiaCron = "0 30 8 * * ?";
        private String londonCron = "0 30 14 * * ?";
        private String newYorkCron = "0 0 20 * * ?";
        private List<String> symbols = new ArrayList<>(List.of("XAUUSD"));

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isPushWebhook() { return pushWebhook; }
        public void setPushWebhook(boolean pushWebhook) { this.pushWebhook = pushWebhook; }
        public String getTimezone() { return timezone; }
        public void setTimezone(String timezone) { this.timezone = timezone; }
        public String getAsiaCron() { return asiaCron; }
        public void setAsiaCron(String asiaCron) { this.asiaCron = asiaCron; }
        public String getLondonCron() { return londonCron; }
        public void setLondonCron(String londonCron) { this.londonCron = londonCron; }
        public String getNewYorkCron() { return newYorkCron; }
        public void setNewYorkCron(String newYorkCron) { this.newYorkCron = newYorkCron; }
        public List<String> getSymbols() { return symbols; }
        public void setSymbols(List<String> symbols) {
            this.symbols = symbols == null ? new ArrayList<>() : new ArrayList<>(symbols);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class LiveMarketSyncConfig {
        private boolean enabled = false;
        private boolean runOnStartup = true;
        private int startupDelaySec = 5;
        private String cronExpression = "";
        private int intervalSec = 60;
        private List<String> symbols = new ArrayList<>(List.of("XAUUSD", "EURUSD", "USDJPY", "GBPJPY"));
        private int totalMinutes = 720;
        private int warmupCacheSec = 600;
        private String aiMode = "mock";
        private int threads = 4;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isRunOnStartup() {
            return runOnStartup;
        }

        public void setRunOnStartup(boolean runOnStartup) {
            this.runOnStartup = runOnStartup;
        }

        public int getStartupDelaySec() {
            return startupDelaySec;
        }

        public void setStartupDelaySec(int startupDelaySec) {
            this.startupDelaySec = startupDelaySec;
        }

        public String getCronExpression() {
            return cronExpression;
        }

        public void setCronExpression(String cronExpression) {
            this.cronExpression = cronExpression == null ? "" : cronExpression;
        }

        public int getIntervalSec() {
            return intervalSec;
        }

        public void setIntervalSec(int intervalSec) {
            this.intervalSec = intervalSec;
        }

        public List<String> getSymbols() {
            return symbols;
        }

        public void setSymbols(List<String> symbols) {
            this.symbols = symbols == null ? new ArrayList<>() : new ArrayList<>(symbols);
        }

        public int getTotalMinutes() {
            return totalMinutes;
        }

        public void setTotalMinutes(int totalMinutes) {
            this.totalMinutes = totalMinutes;
        }

        public int getWarmupCacheSec() {
            return warmupCacheSec;
        }

        public void setWarmupCacheSec(int warmupCacheSec) {
            this.warmupCacheSec = warmupCacheSec;
        }

        public String getAiMode() {
            return aiMode;
        }

        public void setAiMode(String aiMode) {
            this.aiMode = aiMode;
        }

        public int getThreads() {
            return threads;
        }

        public void setThreads(int threads) {
            this.threads = threads;
        }
    }
}
