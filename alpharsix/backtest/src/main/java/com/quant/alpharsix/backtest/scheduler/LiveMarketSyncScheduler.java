package com.quant.alpharsix.backtest.scheduler;

import org.quartz.CronScheduleBuilder;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight embedded Quartz 2.5.0 (RAMJobStore) job scheduler managing periodic
 * live market data synchronization and multi-timeframe engine refresh for the control plane.
 */
public final class LiveMarketSyncScheduler implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(LiveMarketSyncScheduler.class);
    private static final String GROUP = "alpharsix-live";
    private static final String BRIEFING_GROUP = "alpharsix-briefing";
    private static final String HEALTH_GROUP = "alpharsix-datasource-health";
    static final JobKey JOB_KEY = JobKey.jobKey("live-market-sync", GROUP);
    static final TriggerKey TRIGGER_KEY = TriggerKey.triggerKey("live-market-sync-trigger", GROUP);
    static final JobKey BRIEF_JOB_KEY = JobKey.jobKey("session-briefing", BRIEFING_GROUP);
    static final TriggerKey BRIEF_ASIA_TRIGGER = TriggerKey.triggerKey("briefing-asia-trigger", BRIEFING_GROUP);
    static final TriggerKey BRIEF_LONDON_TRIGGER = TriggerKey.triggerKey("briefing-london-trigger", BRIEFING_GROUP);
    static final TriggerKey BRIEF_NY_TRIGGER = TriggerKey.triggerKey("briefing-ny-trigger", BRIEFING_GROUP);
    static final JobKey HEALTH_JOB_KEY = JobKey.jobKey("datasource-health-check", HEALTH_GROUP);
    static final TriggerKey HEALTH_TRIGGER_KEY = TriggerKey.triggerKey("datasource-health-check-trigger", HEALTH_GROUP);
    private static final int MAX_HISTORY = 20;

    @FunctionalInterface
    public interface SyncExecutor {
        Map<String, Object> execute(SchedulerConfig.LiveMarketSyncConfig config) throws Exception;
    }

    @FunctionalInterface
    public interface BriefingExecutor {
        void execute(String sessionCode, SchedulerConfig.SessionBriefingScheduleConfig config) throws Exception;
    }

    @FunctionalInterface
    public interface HealthCheckExecutor {
        Map<String, Object> execute() throws Exception;
    }

    private final SyncExecutor executor;
    private final BriefingExecutor briefingExecutor;
    private volatile HealthCheckExecutor healthCheckExecutor;
    private volatile boolean healthCheckEnabled = false;
    private volatile int healthCheckIntervalSec = 60;
    private final AtomicBoolean healthCheckRunning = new AtomicBoolean(false);
    private final AtomicLong healthCheckTotalRuns = new AtomicLong(0);
    private volatile long lastHealthCheckUtcMs = 0L;
    private volatile String lastHealthCheckStatus = "IDLE";
    private volatile String lastHealthCheckError = null;
    private final Object lifecycleLock = new Object();
    private final Deque<Map<String, Object>> recentHistory = new ArrayDeque<>(MAX_HISTORY);

    private volatile SchedulerConfig currentConfig;
    private final Scheduler managedScheduler;
    private volatile Scheduler scheduler;
    private volatile boolean started = false;
    private volatile boolean paused = false;

    private final AtomicBoolean jobRunning = new AtomicBoolean(false);
    private final AtomicLong totalRuns = new AtomicLong(0);
    private final AtomicLong successRuns = new AtomicLong(0);
    private final AtomicLong failedRuns = new AtomicLong(0);
    private final AtomicLong briefingTotalRuns = new AtomicLong(0);
    private volatile String lastBriefingSession = null;
    private volatile long lastBriefingUtcMs = 0L;
    private volatile String lastBriefingStatus = "IDLE";
    private volatile String lastBriefingError = null;
    private volatile long lastStartedUtcMs = 0L;
    private volatile long lastFinishedUtcMs = 0L;
    private volatile long lastSuccessUtcMs = 0L;
    private volatile long lastElapsedMs = 0L;
    private volatile String lastRunId = null;
    private volatile String lastStatus = "IDLE";
    private volatile String lastError = null;
    private volatile String lastTriggerKind = null;

    public LiveMarketSyncScheduler(SchedulerConfig initialConfig, SyncExecutor executor) {
        this(initialConfig, executor, null);
    }

    public LiveMarketSyncScheduler(
            SchedulerConfig initialConfig,
            SyncExecutor executor,
            BriefingExecutor briefingExecutor
    ) {
        this(initialConfig, executor, briefingExecutor, null);
    }

    public LiveMarketSyncScheduler(
            SchedulerConfig initialConfig,
            SyncExecutor executor,
            BriefingExecutor briefingExecutor,
            Scheduler managedScheduler
    ) {
        this.managedScheduler = managedScheduler;
        this.currentConfig = initialConfig != null ? initialConfig : SchedulerConfig.defaultsDisabled();
        this.currentConfig.validateAndNormalize();
        this.executor = executor;
        this.briefingExecutor = briefingExecutor;
    }

    public void start() {
        synchronized (lifecycleLock) {
            if (started) {
                return;
            }
            try {
                Scheduler sched = managedScheduler != null ? managedScheduler : createStandaloneScheduler();
                sched.getContext().put(LiveMarketSyncJob.CTX_OWNER_KEY, this);

                JobDetail job = JobBuilder.newJob(LiveMarketSyncJob.class)
                        .withIdentity(JOB_KEY)
                        .withDescription("Periodic free market K-line sync + 8-TF alpharsix engine refresh")
                        .storeDurably(true)
                        .build();
                sched.addJob(job, true);

                JobDetail briefJob = JobBuilder.newJob(SessionBriefingJob.class)
                        .withIdentity(BRIEF_JOB_KEY)
                        .withDescription("Automated Asia/London/NewYork AI session briefing generator")
                        .storeDurably(true)
                        .build();
                sched.addJob(briefJob, true);

                JobDetail healthJob = JobBuilder.newJob(DataSourceHealthCheckJob.class)
                        .withIdentity(HEALTH_JOB_KEY)
                        .withDescription("Periodic K-line data source health check & auto-switch evaluator")
                        .storeDurably(true)
                        .build();
                sched.addJob(healthJob, true);

                this.scheduler = sched;
                if (managedScheduler == null) sched.start();
                this.started = true;
                this.paused = false;

                configureTriggerLocked(this.currentConfig.getLiveMarketSync(), true);
                configureBriefingTriggersLocked(this.currentConfig.getSessionBriefing());
                configureHealthCheckTriggerLocked();
                log.info("Quartz LiveMarketSyncScheduler started (enabled={}, intervalSec={}, cron='{}', symbols={}, briefingAuto={})",
                        currentConfig.getLiveMarketSync().isEnabled(),
                        currentConfig.getLiveMarketSync().getIntervalSec(),
                        currentConfig.getLiveMarketSync().getCronExpression(),
                        currentConfig.getLiveMarketSync().getSymbols(),
                        currentConfig.getSessionBriefing().isEnabled());
            } catch (SchedulerException ex) {
                throw new IllegalStateException("Failed to initialize Quartz LiveMarketSyncScheduler", ex);
            }
        }
    }

    private static Scheduler createStandaloneScheduler() throws SchedulerException {
        Properties props = new Properties();
        props.setProperty("org.quartz.scheduler.instanceName",
                "AlpharsixAdminScheduler-" + UUID.randomUUID().toString().substring(0, 8));
        props.setProperty("org.quartz.scheduler.instanceId", "AUTO");
        props.setProperty("org.quartz.threadPool.class", "org.quartz.simpl.SimpleThreadPool");
        props.setProperty("org.quartz.threadPool.threadCount", "4");
        props.setProperty("org.quartz.threadPool.threadPriority", "5");
        props.setProperty("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore");
        props.setProperty("org.quartz.scheduler.skipUpdateCheck", "true");

        StdSchedulerFactory factory = new StdSchedulerFactory(props);
        return factory.getScheduler();
    }

    public void applyConfig(SchedulerConfig newConfig) {
        if (newConfig == null) {
            throw new IllegalArgumentException("SchedulerConfig 不能为空");
        }
        newConfig.validateAndNormalize();
        synchronized (lifecycleLock) {
            this.currentConfig = newConfig;
            this.paused = false;
            if (started && scheduler != null) {
                try {
                    configureTriggerLocked(newConfig.getLiveMarketSync(), false);
                    configureBriefingTriggersLocked(newConfig.getSessionBriefing());
                    if (newConfig.getLiveMarketSync().isEnabled()) {
                        scheduler.resumeJob(JOB_KEY);
                    }
                } catch (SchedulerException ex) {
                    throw new IllegalStateException("重新调度 Quartz Trigger 失败: " + ex.getMessage(), ex);
                }
            }
        }
    }

    public void pause() {
        synchronized (lifecycleLock) {
            ensureStartedLocked();
            try {
                scheduler.pauseJob(JOB_KEY);
                paused = true;
                log.info("Quartz LiveMarketSyncScheduler paused");
            } catch (SchedulerException ex) {
                throw new IllegalStateException("暂停定时任务失败: " + ex.getMessage(), ex);
            }
        }
    }

    public void resume() {
        synchronized (lifecycleLock) {
            ensureStartedLocked();
            try {
                if (!currentConfig.getLiveMarketSync().isEnabled()) {
                    currentConfig.getLiveMarketSync().setEnabled(true);
                    configureTriggerLocked(currentConfig.getLiveMarketSync(), false);
                } else {
                    scheduler.resumeJob(JOB_KEY);
                }
                paused = false;
                log.info("Quartz LiveMarketSyncScheduler resumed");
            } catch (SchedulerException ex) {
                throw new IllegalStateException("恢复定时任务失败: " + ex.getMessage(), ex);
            }
        }
    }

    public void triggerNow() {
        synchronized (lifecycleLock) {
            ensureStartedLocked();
            try {
                scheduler.triggerJob(JOB_KEY);
                log.info("Quartz LiveMarketSyncScheduler manual trigger dispatched");
            } catch (SchedulerException ex) {
                throw new IllegalStateException("立即触发定时任务失败: " + ex.getMessage(), ex);
            }
        }
    }

    void runJobCycle(String triggerKind) {
        if (!jobRunning.compareAndSet(false, true)) {
            log.info("LiveMarketSyncJob skipped: previous cycle still running");
            return;
        }
        long t0 = System.currentTimeMillis();
        lastStartedUtcMs = t0;
        lastTriggerKind = triggerKind;
        totalRuns.incrementAndGet();

        SchedulerConfig.LiveMarketSyncConfig cfg = currentConfig.getLiveMarketSync();
        String runId = null;
        String status = "SUCCESS";
        String errMsg = null;

        try {
            Map<String, Object> result = executor.execute(cfg);
            if (result != null && result.get("refresh") instanceof Map<?, ?> refreshMap
                    && refreshMap.get("runId") != null) {
                runId = String.valueOf(refreshMap.get("runId"));
            } else if (result != null && result.get("runId") != null) {
                runId = String.valueOf(result.get("runId"));
            }
            successRuns.incrementAndGet();
            lastRunId = runId;
            lastStatus = "SUCCESS";
            lastError = null;
            log.info("Quartz live market sync cycle succeeded in {}ms (runId={}, symbols={})",
                    System.currentTimeMillis() - t0, runId, cfg.getSymbols());
        } catch (Exception ex) {
            failedRuns.incrementAndGet();
            status = "FAILED";
            errMsg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            lastStatus = "FAILED";
            lastError = errMsg;
            log.warn("Quartz live market sync cycle failed in {}ms: {}", System.currentTimeMillis() - t0, errMsg);
        } finally {
            long finished = System.currentTimeMillis();
            lastFinishedUtcMs = finished;
            if ("SUCCESS".equals(status)) lastSuccessUtcMs = finished;
            lastElapsedMs = finished - t0;
            jobRunning.set(false);

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("startedAtUtcIso", Instant.ofEpochMilli(t0).toString());
            record.put("finishedAtUtcIso", Instant.ofEpochMilli(finished).toString());
            record.put("elapsedMs", lastElapsedMs);
            record.put("status", status);
            record.put("runId", runId);
            record.put("trigger", triggerKind);
            record.put("symbols", List.copyOf(cfg.getSymbols()));
            if (errMsg != null) {
                record.put("error", errMsg);
            }
            synchronized (recentHistory) {
                recentHistory.addFirst(record);
                while (recentHistory.size() > MAX_HISTORY) {
                    recentHistory.removeLast();
                }
            }
        }
    }

    void runBriefingCycle(String sessionCode) {
        if (briefingExecutor == null) {
            return;
        }
        SchedulerConfig.SessionBriefingScheduleConfig bcfg = currentConfig.getSessionBriefing();
        if (!bcfg.isEnabled()) {
            return;
        }
        briefingTotalRuns.incrementAndGet();
        lastBriefingSession = sessionCode;
        try {
            briefingExecutor.execute(sessionCode, bcfg);
            lastBriefingStatus = "SUCCESS";
            lastBriefingError = null;
            lastBriefingUtcMs = System.currentTimeMillis();
            log.info("Quartz SessionBriefingJob succeeded (session={}, symbols={})", sessionCode, bcfg.getSymbols());
        } catch (Exception ex) {
            lastBriefingStatus = "FAILED";
            lastBriefingError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            lastBriefingUtcMs = System.currentTimeMillis();
            log.warn("Quartz SessionBriefingJob failed (session={}): {}", sessionCode, lastBriefingError);
        }
    }

    public SchedulerConfig getConfig() {
        return currentConfig;
    }

    public Map<String, Object> getStatus() {
        SchedulerConfig.LiveMarketSyncConfig cfg = currentConfig.getLiveMarketSync();
        String state = resolveState(cfg);
        Date nextFire = null;
        Date prevFire = null;
        if (started && scheduler != null) {
            try {
                Trigger t = scheduler.getTrigger(TRIGGER_KEY);
                if (t != null) {
                    nextFire = t.getNextFireTime();
                    prevFire = t.getPreviousFireTime();
                }
            } catch (SchedulerException ignored) {
                // Best-effort status read
            }
        }

        List<Map<String, Object>> historyCopy;
        synchronized (recentHistory) {
            historyCopy = new ArrayList<>(recentHistory);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("middleware", "Quartz 2.5.0 (RAMJobStore)");
        out.put("jobName", JOB_KEY.getName());
        out.put("jobGroup", JOB_KEY.getGroup());
        out.put("enabled", cfg.isEnabled());
        out.put("state", state);
        out.put("runningNow", jobRunning.get());
        out.put("scheduleMode", cfg.getCronExpression().isBlank() ? "FIXED_INTERVAL" : "CRON");
        out.put("intervalSec", cfg.getIntervalSec());
        out.put("cronExpression", cfg.getCronExpression());
        out.put("nextFireUtcIso", nextFire != null ? nextFire.toInstant().toString() : null);
        out.put("previousFireUtcIso", prevFire != null ? prevFire.toInstant().toString() : null);
        out.put("totalRuns", totalRuns.get());
        out.put("successRuns", successRuns.get());
        out.put("failedRuns", failedRuns.get());
        out.put("lastStatus", lastStatus);
        out.put("lastTriggerKind", lastTriggerKind);
        out.put("lastRunId", lastRunId);
        out.put("lastElapsedMs", lastElapsedMs);
        out.put("lastStartedUtcIso", lastStartedUtcMs > 0 ? Instant.ofEpochMilli(lastStartedUtcMs).toString() : null);
        out.put("lastFinishedUtcIso", lastFinishedUtcMs > 0 ? Instant.ofEpochMilli(lastFinishedUtcMs).toString() : null);
        out.put("lastError", lastError);
        long completedSuccess = lastSuccessUtcMs;
        out.put("lastSuccessUtcIso", completedSuccess > 0 ? Instant.ofEpochMilli(completedSuccess).toString() : null);
        out.put("configuredSymbols", List.copyOf(cfg.getSymbols()));
        out.put("config", cfg);
        out.put("sessionBriefing", buildBriefingStatus());
        out.put("dataSourceHealthCheck", getHealthCheckStatus());
        out.put("recentHistory", historyCopy);
        return out;
    }

    public void setHealthCheckExecutor(HealthCheckExecutor executor, boolean enabled, int intervalSec) {
        synchronized (lifecycleLock) {
            this.healthCheckExecutor = executor;
            this.healthCheckEnabled = enabled;
            this.healthCheckIntervalSec = Math.max(10, Math.min(3600, intervalSec));
            if (started && scheduler != null) {
                try {
                    configureHealthCheckTriggerLocked();
                } catch (SchedulerException ex) {
                    log.warn("Failed to reconfigure data source health check trigger: {}", ex.getMessage());
                }
            }
        }
    }

    public void updateHealthCheckSchedule(boolean enabled, int intervalSec) {
        synchronized (lifecycleLock) {
            this.healthCheckEnabled = enabled;
            this.healthCheckIntervalSec = Math.max(10, Math.min(3600, intervalSec));
            if (started && scheduler != null) {
                try {
                    configureHealthCheckTriggerLocked();
                    log.info("Quartz DataSourceHealthCheck schedule updated (enabled={}, intervalSec={})",
                            this.healthCheckEnabled, this.healthCheckIntervalSec);
                } catch (SchedulerException ex) {
                    throw new IllegalStateException("重新调度数据源健康排查任务失败: " + ex.getMessage(), ex);
                }
            }
        }
    }

    void runHealthCheckCycle() {
        HealthCheckExecutor exec = this.healthCheckExecutor;
        if (exec == null || !this.healthCheckEnabled) {
            return;
        }
        if (!healthCheckRunning.compareAndSet(false, true)) {
            return;
        }
        healthCheckTotalRuns.incrementAndGet();
        try {
            Map<String, Object> res = exec.execute();
            lastHealthCheckStatus = Boolean.TRUE.equals(res != null ? res.get("autoSwitched") : null)
                    ? "AUTO_SWITCHED" : "OK";
            lastHealthCheckError = null;
            lastHealthCheckUtcMs = System.currentTimeMillis();
        } catch (Exception ex) {
            lastHealthCheckStatus = "ERROR";
            lastHealthCheckError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            lastHealthCheckUtcMs = System.currentTimeMillis();
            log.warn("Quartz DataSourceHealthCheckJob failed: {}", lastHealthCheckError);
        } finally {
            healthCheckRunning.set(false);
        }
    }

    public Map<String, Object> getHealthCheckStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", healthCheckEnabled);
        m.put("intervalSec", healthCheckIntervalSec);
        m.put("runningNow", healthCheckRunning.get());
        m.put("totalRuns", healthCheckTotalRuns.get());
        m.put("lastStatus", lastHealthCheckStatus);
        m.put("lastUtcIso", lastHealthCheckUtcMs > 0 ? Instant.ofEpochMilli(lastHealthCheckUtcMs).toString() : null);
        m.put("lastError", lastHealthCheckError);
        m.put("nextFireUtcIso", nextFireIso(HEALTH_TRIGGER_KEY));
        return m;
    }

    private void configureHealthCheckTriggerLocked() throws SchedulerException {
        if (scheduler.checkExists(HEALTH_TRIGGER_KEY)) {
            scheduler.unscheduleJob(HEALTH_TRIGGER_KEY);
        }
        if (healthCheckExecutor == null || !healthCheckEnabled) {
            return;
        }
        Trigger t = TriggerBuilder.newTrigger()
                .withIdentity(HEALTH_TRIGGER_KEY)
                .forJob(HEALTH_JOB_KEY)
                .startAt(Date.from(Instant.now().plusSeconds(Math.min(10, healthCheckIntervalSec))))
                .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                        .withIntervalInSeconds(healthCheckIntervalSec)
                        .repeatForever()
                        .withMisfireHandlingInstructionNextWithRemainingCount())
                .build();
        scheduler.scheduleJob(t);
    }

    private Map<String, Object> buildBriefingStatus() {
        SchedulerConfig.SessionBriefingScheduleConfig bcfg = currentConfig.getSessionBriefing();
        Map<String, Object> bm = new LinkedHashMap<>();
        bm.put("enabled", bcfg.isEnabled());
        bm.put("pushWebhook", bcfg.isPushWebhook());
        bm.put("timezone", bcfg.getTimezone());
        bm.put("symbols", bcfg.getSymbols());
        bm.put("asiaCron", bcfg.getAsiaCron());
        bm.put("londonCron", bcfg.getLondonCron());
        bm.put("newYorkCron", bcfg.getNewYorkCron());
        bm.put("nextAsiaFireUtcIso", nextFireIso(BRIEF_ASIA_TRIGGER));
        bm.put("nextLondonFireUtcIso", nextFireIso(BRIEF_LONDON_TRIGGER));
        bm.put("nextNewYorkFireUtcIso", nextFireIso(BRIEF_NY_TRIGGER));
        bm.put("totalRuns", briefingTotalRuns.get());
        bm.put("lastSession", lastBriefingSession);
        bm.put("lastStatus", lastBriefingStatus);
        bm.put("lastUtcIso", lastBriefingUtcMs > 0 ? Instant.ofEpochMilli(lastBriefingUtcMs).toString() : null);
        bm.put("lastError", lastBriefingError);
        return bm;
    }

    private String nextFireIso(TriggerKey key) {
        if (!started || scheduler == null) {
            return null;
        }
        try {
            Trigger t = scheduler.getTrigger(key);
            return (t != null && t.getNextFireTime() != null) ? t.getNextFireTime().toInstant().toString() : null;
        } catch (SchedulerException ex) {
            return null;
        }
    }

    public Map<String, Object> getSummary() {
        Map<String, Object> full = getStatus();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("middleware", full.get("middleware"));
        summary.put("enabled", full.get("enabled"));
        summary.put("state", full.get("state"));
        summary.put("runningNow", full.get("runningNow"));
        summary.put("scheduleMode", full.get("scheduleMode"));
        summary.put("intervalSec", full.get("intervalSec"));
        summary.put("cronExpression", full.get("cronExpression"));
        summary.put("nextFireUtcIso", full.get("nextFireUtcIso"));
        summary.put("totalRuns", full.get("totalRuns"));
        summary.put("successRuns", full.get("successRuns"));
        summary.put("failedRuns", full.get("failedRuns"));
        summary.put("lastStatus", full.get("lastStatus"));
        summary.put("lastRunId", full.get("lastRunId"));
        summary.put("lastFinishedUtcIso", full.get("lastFinishedUtcIso"));
        summary.put("lastSuccessUtcIso", full.get("lastSuccessUtcIso"));
        summary.put("configuredSymbols", full.get("configuredSymbols"));
        return summary;
    }

    @Override
    public void close() {
        synchronized (lifecycleLock) {
            if (scheduler != null) {
                try {
                    if (!scheduler.isShutdown()) {
                        if (managedScheduler == null) scheduler.shutdown(false);
                    }
                } catch (SchedulerException ex) {
                    log.warn("Error shutting down Quartz scheduler: {}", ex.getMessage());
                } finally {
                    scheduler = null;
                    started = false;
                }
            }
        }
    }

    private void configureTriggerLocked(SchedulerConfig.LiveMarketSyncConfig cfg, boolean initialBoot) throws SchedulerException {
        if (scheduler.checkExists(TRIGGER_KEY)) {
            scheduler.unscheduleJob(TRIGGER_KEY);
        }
        if (!cfg.isEnabled()) {
            return;
        }

        TriggerBuilder<Trigger> tb = TriggerBuilder.newTrigger()
                .withIdentity(TRIGGER_KEY)
                .forJob(JOB_KEY);

        if (!cfg.getCronExpression().isBlank()) {
            tb.withSchedule(CronScheduleBuilder.cronSchedule(cfg.getCronExpression())
                    .inTimeZone(TimeZone.getTimeZone("UTC"))
                    .withMisfireHandlingInstructionDoNothing());
            if (initialBoot && cfg.isRunOnStartup()) {
                tb.startAt(Date.from(Instant.now().plusSeconds(cfg.getStartupDelaySec())));
            } else {
                tb.startNow();
            }
        } else {
            long firstDelaySec = (initialBoot && cfg.isRunOnStartup())
                    ? cfg.getStartupDelaySec()
                    : cfg.getIntervalSec();
            tb.startAt(Date.from(Instant.now().plusSeconds(firstDelaySec)))
                    .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                            .withIntervalInSeconds(cfg.getIntervalSec())
                            .repeatForever()
                            .withMisfireHandlingInstructionNextWithRemainingCount());
        }

        scheduler.scheduleJob(tb.build());
    }

    private void configureBriefingTriggersLocked(SchedulerConfig.SessionBriefingScheduleConfig bcfg) throws SchedulerException {
        for (TriggerKey tk : List.of(BRIEF_ASIA_TRIGGER, BRIEF_LONDON_TRIGGER, BRIEF_NY_TRIGGER)) {
            if (scheduler.checkExists(tk)) {
                scheduler.unscheduleJob(tk);
            }
        }
        if (briefingExecutor == null || bcfg == null || !bcfg.isEnabled()) {
            return;
        }
        TimeZone tz = TimeZone.getTimeZone(bcfg.getTimezone());
        scheduleSingleBriefingTrigger(BRIEF_ASIA_TRIGGER, "ASIA", bcfg.getAsiaCron(), tz);
        scheduleSingleBriefingTrigger(BRIEF_LONDON_TRIGGER, "LONDON", bcfg.getLondonCron(), tz);
        scheduleSingleBriefingTrigger(BRIEF_NY_TRIGGER, "NEW_YORK", bcfg.getNewYorkCron(), tz);
    }

    private void scheduleSingleBriefingTrigger(TriggerKey key, String sessionCode, String cron, TimeZone tz) throws SchedulerException {
        if (cron == null || cron.isBlank()) {
            return;
        }
        Trigger t = TriggerBuilder.newTrigger()
                .withIdentity(key)
                .forJob(BRIEF_JOB_KEY)
                .usingJobData(SessionBriefingJob.DATA_SESSION_KEY, sessionCode)
                .withSchedule(CronScheduleBuilder.cronSchedule(cron.trim())
                        .inTimeZone(tz)
                        .withMisfireHandlingInstructionDoNothing())
                .build();
        scheduler.scheduleJob(t);
    }

    private String resolveState(SchedulerConfig.LiveMarketSyncConfig cfg) {
        if (!started || scheduler == null) {
            return "STOPPED";
        }
        if (!cfg.isEnabled()) {
            return "DISABLED";
        }
        if (paused) {
            return "PAUSED";
        }
        return "RUNNING";
    }

    private void ensureStartedLocked() {
        if (!started || scheduler == null) {
            throw new IllegalStateException("Quartz 调度器尚未启动");
        }
    }
}
