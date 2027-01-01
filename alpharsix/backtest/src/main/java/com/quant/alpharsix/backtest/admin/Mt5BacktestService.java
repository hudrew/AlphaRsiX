package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.service.Mt5BacktestAiService;
import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.common.enums.BrokerTimeZoneMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Full-lifecycle MT5 Strategy Tester orchestration, Manual/Auto Archive library,
 * A/B version comparison, and AI backtest diagnosis service.
 *
 * <p>Architectural Guardrails:
 * <ul>
 *   <li>Completely isolated from {@code alpharsix-engine}, {@code alpharsix-indicator}, and
 *       the strategy-agnostic alpharsix evaluation scorecard ({@code /scorecard}).</li>
 *   <li>Consumes platform alpharsix history strictly read-only for trade alpharsix attribution.</li>
 *   <li>Never executes live orders or modifies live broker positions.</li>
 * </ul>
 */
public final class Mt5BacktestService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Mt5BacktestService.class);
    private static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();
    private static final ObjectMapper YAML = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml();
    private static final int MAX_JOBS_RETAINED = 120;

    private final Path configYamlPath;
    private final Path outputDir;
    private final Path rootDir;
    private final Path archivesDir;
    private final Path archivesIndexPath;
    private final Path jobsHistoryPath;
    private final Mt5BacktestJobFiles jobFiles;
    private final AdminEventBus eventBus;
    private final Supplier<AiAdvisorConfig> aiConfigSupplier;

    private final Object stateLock = new Object();
    private volatile Mt5BacktestConfig config;
    private final Map<String, BacktestJob> jobs = new ConcurrentHashMap<>();
    private final List<String> jobOrder = new CopyOnWriteArrayList<>();
    private final Map<String, ArchiveSummary> archiveIndex = new ConcurrentHashMap<>();
    private final Map<String, AgentState> agents = new ConcurrentHashMap<>();
    private final Mt5BacktestArchiveStore archiveStore;
    private final Mt5BacktestReviewCoordinator reviewCoordinator;

    private final ExecutorService asyncExec = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "mt5-bt-worker");
        t.setDaemon(true);
        return t;
    });

    public Mt5BacktestService(
            Path configYamlPath,
            Path outputDir,
            AdminEventBus eventBus,
            Supplier<AiAdvisorConfig> aiConfigSupplier
    ) {
        this.configYamlPath = configYamlPath;
        this.outputDir = outputDir;
        this.rootDir = outputDir.resolve("mt5_backtest");
        this.archivesDir = rootDir.resolve("archives");
        this.archivesIndexPath = rootDir.resolve("archives_index.json");
        this.jobsHistoryPath = rootDir.resolve("jobs_history.json");
        this.jobFiles = new Mt5BacktestJobFiles(rootDir.resolve("job_files"));
        this.eventBus = eventBus;
        this.aiConfigSupplier = aiConfigSupplier != null ? aiConfigSupplier : AiAdvisorConfig::defaults;
        try {
            Files.createDirectories(archivesDir);
        } catch (IOException ex) {
            log.warn("Failed to create MT5 backtest directories: {}", ex.getMessage());
        }
        this.config = loadOrInitConfig();
        this.archiveStore = new Mt5BacktestArchiveStore(
                this.outputDir, this.archivesDir, this.archivesIndexPath, this.jobFiles,
                this.stateLock, this.archiveIndex, () -> this.config, this::broadcast,
                this.jobs::containsKey,
                archiveId -> asyncExec.submit(() -> {
                    try {
                        runAiReview(archiveId, "", "", false, this.aiConfigSupplier.get());
                    } catch (Exception ex) {
                        log.warn("Auto AI review failed for {}: {}", archiveId, ex.getMessage());
                    }
                })
        );
        this.reviewCoordinator = new Mt5BacktestReviewCoordinator(
                this.archiveStore, this.stateLock, this.aiConfigSupplier, this::broadcast
        );
        loadJobsHistory();
        this.archiveStore.loadArchiveIndex();
    }

    @Override
    public void close() {
        asyncExec.shutdownNow();
    }

    // ==================== CONFIG & AUTH ====================

    public Mt5BacktestConfig getConfig() {
        return config;
    }

    public Mt5BacktestConfig updateConfig(Mt5BacktestConfig incoming) throws IOException {
        if (incoming == null) {
            throw new IllegalArgumentException("配置不能为空");
        }
        incoming.normalize();
        synchronized (stateLock) {
            this.config = incoming;
            saveYamlAtomic(configYamlPath, incoming);
            archiveStore.pruneAutoArchivesLocked();
            archiveStore.persistArchiveIndexLocked();
        }
        broadcast("MT5_BT_STATUS", Map.of("reason", "CONFIG_UPDATED"));
        return incoming;
    }

    public String expectedAgentToken() {
        String env = System.getenv("MT5_BRIDGE_TOKEN");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String cfgTok = config != null ? config.getAgentToken() : "";
        return cfgTok == null ? "" : cfgTok.trim();
    }

    public boolean verifyAgentToken(String provided) {
        String expected = expectedAgentToken();
        if (expected.isEmpty()) return true;
        return expected.equals(provided == null ? "" : provided.trim());
    }

    // ==================== OVERVIEW & AGENT PROTOCOL ====================

    public Map<String, Object> getOverview() {
        long now = System.currentTimeMillis();
        long timeoutMs = Math.max(5, config.getAgentHeartbeatTimeoutSec()) * 1000L;

        List<Map<String, Object>> agentList = new ArrayList<>();
        boolean anyOnline = false;
        Set<String> experts = new LinkedHashSet<>();
        Set<String> presets = new LinkedHashSet<>();
        for (AgentState st : agents.values()) {
            boolean online = (now - st.lastHeartbeatUtcMs) <= timeoutMs;
            if (online) anyOnline = true;
            experts.addAll(st.discoveredExperts);
            presets.addAll(st.discoveredPresets);
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("agentId", st.agentId);
            am.put("hostName", st.hostName);
            am.put("version", st.version);
            am.put("mt5TerminalPath", st.mt5TerminalPath);
            am.put("mt5DataDir", st.mt5DataDir);
            am.put("watchDirs", st.watchDirs);
            am.put("runningJobId", st.runningJobId);
            am.put("lastHeartbeatUtcMs", st.lastHeartbeatUtcMs);
            am.put("online", online);
            am.put("expertCount", st.discoveredExperts.size());
            am.put("presetCount", st.discoveredPresets.size());
            agentList.add(am);
        }

        List<ArchiveSummary> allArch = new ArrayList<>(archiveIndex.values());
        long autoCount = allArch.stream().filter(a -> "AUTO".equalsIgnoreCase(a.archiveMode)).count();
        long manualCount = allArch.stream().filter(a -> "MANUAL".equalsIgnoreCase(a.archiveMode)).count();
        long stagingCount = allArch.stream().filter(a -> "STAGING".equalsIgnoreCase(a.status)).count();
        long starredCount = allArch.stream().filter(a -> a.starred).count();
        long aiReviewedCount = allArch.stream().filter(a -> a.aiReviewCount > 0).count();
        long runningJobs = jobs.values().stream()
                .filter(j -> "QUEUED".equals(j.status) || "DISPATCHED".equals(j.status) || "RUNNING".equals(j.status) || "PARSING".equals(j.status))
                .count();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agentOnline", anyOnline);
        out.put("agents", agentList);
        out.put("discoveredExperts", new ArrayList<>(experts));
        out.put("discoveredPresets", new ArrayList<>(presets));
        out.put("runningJobCount", runningJobs);
        out.put("totalJobs", jobs.size());
        out.put("totalArchives", allArch.size());
        out.put("autoArchives", autoCount);
        out.put("manualArchives", manualCount);
        out.put("stagingArchives", stagingCount);
        out.put("starredArchives", starredCount);
        out.put("aiReviewedArchives", aiReviewedCount);
        out.put("config", config);
        return out;
    }

    public Map<String, Object> registerOrHeartbeatAgent(Map<String, Object> body) {
        String agentId = str(body.get("agentId"), "win-agent-default");
        AgentState st = agents.computeIfAbsent(agentId, k -> new AgentState());
        st.agentId = agentId;
        st.hostName = str(body.get("hostName"), st.hostName.isBlank() ? "Windows-Host" : st.hostName);
        st.version = str(body.get("version"), "1.0.0");
        if (body.containsKey("mt5TerminalPath")) st.mt5TerminalPath = str(body.get("mt5TerminalPath"), "");
        if (body.containsKey("mt5DataDir")) st.mt5DataDir = str(body.get("mt5DataDir"), "");
        if (body.containsKey("runningJobId")) st.runningJobId = str(body.get("runningJobId"), "");
        if (body.get("watchDirs") instanceof List<?> list) {
            st.watchDirs = list.stream().map(String::valueOf).filter(s -> !s.isBlank()).toList();
        }
        if (body.get("discoveredExperts") instanceof List<?> list) {
            st.discoveredExperts = list.stream().map(String::valueOf).filter(s -> !s.isBlank()).toList();
        }
        if (body.get("discoveredPresets") instanceof List<?> list) {
            st.discoveredPresets = list.stream().map(String::valueOf).filter(s -> !s.isBlank()).toList();
        }
        st.lastHeartbeatUtcMs = System.currentTimeMillis();

        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("ok", true);
        ack.put("serverUtcMs", st.lastHeartbeatUtcMs);
        ack.put("autoArchiveFromWatcher", config.isAutoArchiveEnabled() && config.isAutoArchiveFromWatcher());
        return ack;
    }

    public Map<String, Object> pollNextJobForAgent(String agentId) {
        AgentState st = agents.computeIfAbsent(agentId == null || agentId.isBlank() ? "win-agent-default" : agentId, k -> {
            AgentState a = new AgentState();
            a.agentId = k;
            return a;
        });
        st.lastHeartbeatUtcMs = System.currentTimeMillis();

        synchronized (stateLock) {
            for (int i = jobOrder.size() - 1; i >= 0; i--) {
                BacktestJob job = jobs.get(jobOrder.get(i));
                if (job != null && "QUEUED".equals(job.status) && !job.mockRun) {
                    job.status = "DISPATCHED";
                    job.agentId = st.agentId;
                    job.startedAtUtcMs = System.currentTimeMillis();
                    job.logs.add("[" + utcNowShort() + "] 已分配给本机 Windows Agent: " + st.agentId);
                    st.runningJobId = job.jobId;
                    persistJobsHistoryLocked();
                    broadcast("MT5_BT_STATUS", Map.of("jobId", job.jobId, "status", job.status));
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("hasJob", true);
                    resp.put("job", job);
                    String setOut = (job.rawSetContent != null && !job.rawSetContent.isBlank())
                            ? job.rawSetContent
                            : Mt5BacktestReportParser.serializeSetContent(job.parameters);
                    resp.put("setContent", setOut);
                    return resp;
                }
            }
        }
        return Map.of("hasJob", false, "serverUtcMs", System.currentTimeMillis());
    }

    public BacktestJob updateJobProgress(String jobId, Map<String, Object> body) {
        synchronized (stateLock) {
            BacktestJob job = requireJob(jobId);
            checkAgent(job, body, false);
            if (jobTerminal(job) || "PARSING".equals(job.status)) {
                return job;
            }
            String previousStatus = job.status;
            String st = str(body.get("status"), "").toUpperCase(Locale.ROOT);
            if (!st.isBlank() && List.of("RUNNING", "PARSING", "FAILED", "CANCELLED").contains(st)) {
                job.status = st;
            }
            if (body.get("progressPct") instanceof Number n) {
                job.progressPct = Math.max(0, Math.min(100, n.intValue()));
            }
            String logLine = str(body.get("log"), "");
            if (!logLine.isBlank()) {
                job.logs.add("[" + utcNowShort() + "] " + logLine);
            }
            String err = str(body.get("error"), "");
            if (!err.isBlank()) {
                job.errorMessage = err;
                job.status = "FAILED";
                job.finishedAtUtcMs = System.currentTimeMillis();
            }
            AgentState agent = agents.get(job.agentId);
            if (agent != null) {
                agent.lastHeartbeatUtcMs = System.currentTimeMillis();
                if (jobTerminal(job) && jobId.equals(agent.runningJobId)) agent.runningJobId = "";
            }
            if (!logLine.isBlank() || !err.isBlank() || body.containsKey("progressPct") || !job.status.equals(previousStatus)) {
                persistJobsHistoryLocked();
                broadcast("MT5_BT_STATUS", Map.of("jobId", job.jobId, "status", job.status, "progressPct", job.progressPct));
            }
            return job;
        }
    }

    public Map<String, Object> completeJobFromAgent(String jobId, Map<String, Object> body) throws IOException {
        BacktestJob job;
        synchronized (stateLock) {
            job = requireJob(jobId);
            checkAgent(job, body, false);
            if (jobTerminal(job) || "PARSING".equals(job.status)) {
                return Map.of("ok", "COMPLETED".equals(job.status), "job", job);
            }
            job.status = "PARSING";
            job.progressPct = 90;
            job.logs.add("[" + utcNowShort() + "] 收到 MT5 回测报告，正在解析并执行存档...");
            persistJobsHistoryLocked();
        }

        try {
            String rawFilename = str(body.get("reportFilename"), "report.html");
            var originals = job.mockRun ? List.<Mt5BacktestJobFiles.Download>of()
                    : jobFiles.store(jobId, reportFiles(body, rawFilename));
            var report = originals.stream().filter(file -> "REPORT".equals(file.kind())).findFirst();
            var preset = originals.stream().filter(file -> "SET".equals(file.kind())).findFirst();
            String reportText = report.isPresent()
                    ? Mt5BacktestReportParser.decodeSmartText(Files.readAllBytes(jobFiles.original(jobId, report.get())))
                    : extractPayloadText(body.get("reportContent"), body.get("reportBase64"));
            String setText = preset.isPresent()
                    ? Mt5BacktestReportParser.decodeSmartText(Files.readAllBytes(jobFiles.original(jobId, preset.get())))
                    : extractPayloadText(body.get("setContent"), body.get("setBase64"));
            if (setText.isBlank() && job.parameters != null && !job.parameters.isEmpty()) {
                setText = Mt5BacktestReportParser.serializeSetContent(job.parameters);
            }
            String eaSnippet = str(body.get("eaSourceSnippet"), "");

            Mt5BacktestArchiveStore.ArchiveRequest req = new Mt5BacktestArchiveStore.ArchiveRequest();
            req.name = job.name != null && !job.name.isBlank()
                    ? job.name
                    : (job.eaName + " · " + job.symbol + " " + job.timeframe);
            req.eaName = job.eaName;
            req.eaPath = job.eaPath;
            req.strategyId = job.strategyId;
            req.symbol = job.symbol;
            req.timeframe = job.timeframe;
            req.fromDate = job.fromDate;
            req.toDate = job.toDate;
            req.modelingMode = modelLabel(job.model);
            req.archiveMode = "AUTO";
            req.source = "AGENT_RUN";
            req.jobId = job.jobId;
            req.parentArchiveId = job.parentArchiveId;
            req.notes = job.notes;
            req.tags = job.tags != null ? new ArrayList<>(job.tags) : new ArrayList<>();
            req.reportText = reportText;
            req.reportFilename = report.map(Mt5BacktestJobFiles.Download::filename).orElse(rawFilename);
            req.setText = setText;
            req.eaSourceSnippet = eaSnippet;
            req.forceArchive = !config.isAutoArchiveEnabled() || "MANUAL".equalsIgnoreCase(job.archiveMode);

            Map<String, Object> archived = archiveStore.ingestAndStoreArchive(req);
            String archiveId = String.valueOf(archived.get("archiveId"));

            synchronized (stateLock) {
                job.status = "COMPLETED";
                job.progressPct = 100;
                job.archiveId = archiveId;
                job.finishedAtUtcMs = System.currentTimeMillis();
                job.logs.add("[" + utcNowShort() + "] 解析完成并归档 -> " + archiveId);
                AgentState ag = agents.get(job.agentId);
                if (ag != null && job.jobId.equals(ag.runningJobId)) {
                    ag.runningJobId = "";
                }
                persistJobsHistoryLocked();
            }
            broadcast("MT5_BT_STATUS", Map.of("jobId", job.jobId, "status", "COMPLETED", "archiveId", archiveId));
            return Map.of("ok", true, "job", job, "archive", archived);
        } catch (Exception ex) {
            synchronized (stateLock) {
                job.status = "FAILED";
                job.errorMessage = ex.getMessage();
                job.finishedAtUtcMs = System.currentTimeMillis();
                job.logs.add("[" + utcNowShort() + "] 解析失败: " + ex.getMessage());
                AgentState agent = agents.get(job.agentId);
                if (agent != null && jobId.equals(agent.runningJobId)) agent.runningJobId = "";
                persistJobsHistoryLocked();
            }
            broadcast("MT5_BT_STATUS", Map.of("jobId", job.jobId, "status", "FAILED", "error", ex.getMessage()));
            throw ex;
        }
    }

    private static List<?> reportFiles(Map<String, Object> body, String reportFilename) {
        if (body.get("files") instanceof List<?> files) {
            if (files.stream().filter(item -> item instanceof Map<?, ?> file
                    && "REPORT".equals(file.get("kind"))).count() != 1) {
                throw new IllegalArgumentException("需要一份 MT5 主报告");
            }
            return files;
        }
        var files = new ArrayList<Map<String, String>>();
        if (body.get("reportBase64") instanceof String report && !report.isBlank()) {
            files.add(Map.of("kind", "REPORT", "filename", reportFilename, "base64", plainBase64(report)));
        }
        if (body.get("setBase64") instanceof String preset && !preset.isBlank()) {
            files.add(Map.of("kind", "SET", "filename", "params.set", "base64", plainBase64(preset)));
        }
        return files;
    }

    private BacktestJob requireJob(String jobId) {
        BacktestJob job = jobs.get(jobId);
        if (job == null) throw new IllegalArgumentException("回测任务不存在: " + jobId);
        return job;
    }

    private static boolean jobTerminal(BacktestJob job) {
        return "COMPLETED".equals(job.status) || "FAILED".equals(job.status) || "CANCELLED".equals(job.status);
    }

    private static void checkAgent(BacktestJob job, Map<String, Object> body, boolean required) {
        String agentId = str(body.get("agentId"), "");
        if ((required || !agentId.isEmpty()) && (job.agentId.isEmpty() || !job.agentId.equals(agentId))) {
            throw new IllegalArgumentException("任务未分配给此 Agent");
        }
    }

    public Map<String, Object> appendJobCurve(String jobId, Map<String, Object> body) throws IOException {
        synchronized (stateLock) {
            BacktestJob job = requireJob(jobId);
            checkAgent(job, body, true);
            if (jobTerminal(job) || "PARSING".equals(job.status)) {
                return Map.of("status", job.status, "nextSeq", jobFiles.readCurve(jobId, 0, 1).total());
            }
            if (!job.liveCurve || !(body.get("firstSeq") instanceof Number firstSeq)
                    || !(body.get("points") instanceof List<?> points)) {
                throw new IllegalArgumentException("该任务未启用实时曲线或采样批次无效");
            }
            var converter = new BrokerTimeConverter(job.curveTimeZoneMode, job.curveFixedOffsetHours, job.curveZoneId);
            return Map.of("status", job.status,
                    "nextSeq", jobFiles.appendCurve(jobId, firstSeq.longValue(), points, converter));
        }
    }

    public Map<String, Object> jobCurve(String jobId, long after, int limit) throws IOException {
        BacktestJob job = requireJob(jobId);
        var curve = jobFiles.readCurve(jobId, after, limit);
        return Map.of("enabled", job.liveCurve, "status", job.status, "currency", job.currency,
                "points", curve.points(), "nextSeq", curve.nextSeq(), "total", curve.total(),
                "lastSampleAtUtcMs", curve.lastSampleAtUtcMs());
    }

    public List<?> listJobOriginals(String jobId) throws IOException {
        requireJob(jobId);
        return jobFiles.list(jobId);
    }

    public OriginalDownload jobOriginal(String jobId, String fileId) throws IOException {
        requireJob(jobId);
        var original = jobFiles.list(jobId).stream().filter(file -> file.id().equals(fileId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("回测原件不存在"));
        return new OriginalDownload(original.filename(), jobFiles.original(jobId, original), original.size());
    }

    public record OriginalDownload(String filename, Path path, long size) {}

    // ==================== JOB SUBMISSION & QUEUE ====================

    public List<BacktestJob> listJobs() {
        List<BacktestJob> out = new ArrayList<>();
        for (String id : jobOrder) {
            BacktestJob j = jobs.get(id);
            if (j != null) out.add(j);
        }
        return out;
    }

    public BacktestJob getJob(String jobId) {
        if (jobId == null || jobId.isBlank()) {
            return null;
        }
        return jobs.get(jobId.trim());
    }

    public List<BacktestJob> submitJobs(Map<String, Object> body) {
        String eaPath = str(body.get("eaPath"), str(body.get("eaName"), "Experts\\MyStrategyEA.ex5"));
        String eaName = str(body.get("eaName"), extractEaSimpleName(eaPath));
        String strategyId = str(body.get("strategyId"), "");
        List<String> symbols = readStringList(body.get("symbols"));
        if (symbols.isEmpty()) {
            symbols = List.of(str(body.get("symbol"), config.getDefaults().getSymbol()).toUpperCase(Locale.ROOT));
        }
        List<String> timeframes = readStringList(body.get("timeframes"));
        if (timeframes.isEmpty()) {
            timeframes = List.of(str(body.get("timeframe"), config.getDefaults().getTimeframe()).toUpperCase(Locale.ROOT));
        }

        String fromDate = str(body.get("fromDate"), LocalDate.now(ZoneOffset.UTC).minusMonths(6).toString());
        String toDate = str(body.get("toDate"), LocalDate.now(ZoneOffset.UTC).toString());
        int model = intVal(body.get("model"), config.getDefaults().getModel());
        int executionMode = intVal(body.get("executionMode"), config.getDefaults().getExecutionMode());
        int spread = intVal(body.get("spread"), config.getDefaults().getSpread());
        double deposit = doubleVal(body.get("deposit"), config.getDefaults().getDeposit());
        String currency = str(body.get("currency"), config.getDefaults().getCurrency());
        String leverage = str(body.get("leverage"), config.getDefaults().getLeverage());
        int forwardMode = intVal(body.get("forwardMode"), config.getDefaults().getForwardMode());
        String forwardDate = str(body.get("forwardDate"), "");
        int optimization = intVal(body.get("optimization"), config.getDefaults().getOptimization());
        int optCriterion = intVal(body.get("optimizationCriterion"), config.getDefaults().getOptimizationCriterion());
        boolean visual = boolVal(body.get("visual"), config.getDefaults().isVisual());
        boolean mockRun = boolVal(body.get("mockRun"), false);
        String archiveMode = str(body.get("archiveMode"), config.isAutoArchiveEnabled() ? "AUTO" : "MANUAL").toUpperCase(Locale.ROOT);
        String parentArchiveId = str(body.get("parentArchiveId"), "");
        String baseName = str(body.get("name"), "");
        String notes = str(body.get("notes"), "");
        List<String> tags = readStringList(body.get("tags"));

        List<Mt5BacktestReportParser.SetParamItem> params = parseParamsFromBody(body);

        List<BacktestJob> created = new ArrayList<>();
        synchronized (stateLock) {
            for (String sym : symbols) {
                for (String tf : timeframes) {
                    BacktestJob job = new BacktestJob();
                    job.jobId = "mt5bt_" + Long.toString(System.currentTimeMillis(), 36) + "_" + UUID.randomUUID().toString().substring(0, 4);
                    job.name = !baseName.isBlank()
                            ? (symbols.size() * timeframes.size() > 1 ? baseName + " (" + sym + " " + tf + ")" : baseName)
                            : (eaName + " · " + sym + " " + tf);
                    job.eaName = eaName;
                    job.eaPath = eaPath;
                    job.strategyId = strategyId;
                    job.symbol = normalizeBrokerSymbol(sym);
                    job.timeframe = tf.toUpperCase(Locale.ROOT);
                    job.fromDate = fromDate;
                    job.toDate = toDate;
                    job.model = model;
                    job.executionMode = executionMode;
                    job.spread = spread;
                    job.deposit = deposit;
                    job.currency = currency;
                    job.leverage = leverage;
                    job.forwardMode = forwardMode;
                    job.forwardDate = forwardDate;
                    job.optimization = optimization;
                    job.optimizationCriterion = optCriterion;
                    job.visual = visual;
                    job.mockRun = mockRun;
                    job.liveCurve = boolVal(body.get("liveCurve"), false) && !mockRun
                            && optimization == 0 && forwardMode == 0 && model != 3;
                    job.sampleIntervalSec = config.getCurveSampleIntervalSec();
                    job.curveTimeZoneMode = config.getCurveTimeZoneMode();
                    job.curveFixedOffsetHours = config.getCurveFixedOffsetHours();
                    job.curveZoneId = config.getCurveZoneId();
                    job.archiveMode = archiveMode;
                    job.parentArchiveId = parentArchiveId;
                    job.notes = notes;
                    job.tags = new ArrayList<>(tags);
                    job.parameters = new ArrayList<>(params);
                    job.status = "QUEUED";
                    job.progressPct = 0;
                    job.createdAtUtcMs = System.currentTimeMillis();
                    job.logs.add("[" + utcNowShort() + "] 任务已入队 (" + job.symbol + " " + job.timeframe
                            + ", " + fromDate + " ~ " + toDate + (mockRun ? ", 本地演示模拟" : ", 等待 Windows Agent 认领") + ")");

                    jobs.put(job.jobId, job);
                    jobOrder.add(0, job.jobId);
                    created.add(job);
                }
            }
            for (int i = jobOrder.size() - 1; i >= 0 && jobOrder.size() > MAX_JOBS_RETAINED; i--) {
                String id = jobOrder.get(i);
                if (jobTerminal(jobs.get(id))) {
                    jobOrder.remove(i);
                    jobs.remove(id);
                    removeUnreferencedJobFiles(id);
                }
            }
            persistJobsHistoryLocked();
        }

        for (BacktestJob j : created) {
            broadcast("MT5_BT_STATUS", Map.of("jobId", j.jobId, "status", j.status));
            if (j.mockRun) {
                asyncExec.submit(() -> executeMockJob(j.jobId));
            }
        }
        return created;
    }

    public record AlphaRsiBacktestJobSpec(
            String campaignId,
            String eaName,
            String eaPath,
            String symbol,
            long trainStartUtcMs,
            long trainEndUtcMs,
            long validStartUtcMs,
            long validEndUtcMs,
            int wfaFolds,
            int embargoSec,
            double slippageStressMultiplier,
            double plateauPerturbRatio,
            int minOosTrades,
            List<String> coreFiles,
            String slotRelPath,
            String slotSource,
            String rawSetContent,
            List<String> mutatedParamKeys,
            Map<String, Object> paramBounds,
            String snapshotCsvRelPath,
            int generation,
            Double plateauFloorFitness,
            boolean skipPlateau,
            String timeframe) {
        public AlphaRsiBacktestJobSpec(
                String campaignId,
                String eaName,
                String eaPath,
                String symbol,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                int wfaFolds,
                int embargoSec,
                double slippageStressMultiplier,
                double plateauPerturbRatio,
                int minOosTrades,
                List<String> coreFiles,
                String slotRelPath,
                String slotSource,
                String rawSetContent,
                List<String> mutatedParamKeys,
                Map<String, Object> paramBounds,
                String snapshotCsvRelPath,
                int generation) {
            this(campaignId, eaName, eaPath, symbol, trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs,
                    wfaFolds, embargoSec, slippageStressMultiplier, plateauPerturbRatio, minOosTrades, coreFiles,
                    slotRelPath, slotSource, rawSetContent, mutatedParamKeys, paramBounds, snapshotCsvRelPath,
                    generation, null, false, "M1");
        }

        public AlphaRsiBacktestJobSpec(
                String campaignId,
                String eaName,
                String eaPath,
                String symbol,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                int wfaFolds,
                int embargoSec,
                double slippageStressMultiplier,
                double plateauPerturbRatio,
                int minOosTrades,
                List<String> coreFiles,
                String slotRelPath,
                String slotSource,
                String rawSetContent,
                List<String> mutatedParamKeys,
                Map<String, Object> paramBounds,
                String snapshotCsvRelPath,
                int generation,
                Double plateauFloorFitness,
                boolean skipPlateau) {
            this(campaignId, eaName, eaPath, symbol, trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs,
                    wfaFolds, embargoSec, slippageStressMultiplier, plateauPerturbRatio, minOosTrades, coreFiles,
                    slotRelPath, slotSource, rawSetContent, mutatedParamKeys, paramBounds, snapshotCsvRelPath,
                    generation, plateauFloorFitness, skipPlateau, "M1");
        }
    }

    static String normalizeBrokerSymbol(String raw) {
        if (raw == null || raw.isBlank()) {
            return "XAUUSD";
        }
        String trimmed = raw.trim();
        int dot = trimmed.indexOf('.');
        if (dot > 0) {
            return trimmed.substring(0, dot).toUpperCase(Locale.ROOT) + trimmed.substring(dot);
        }
        return trimmed.toUpperCase(Locale.ROOT);
    }

    public BacktestJob enqueueAlphaRsiJob(AlphaRsiBacktestJobSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("AlphaRsiBacktestJobSpec must not be null");
        }
        BacktestJob job = enqueueAlphaRsiJob(
                spec.campaignId(),
                spec.eaName(),
                spec.eaPath(),
                spec.symbol(),
                spec.trainStartUtcMs(),
                spec.trainEndUtcMs(),
                spec.validStartUtcMs(),
                spec.validEndUtcMs(),
                spec.wfaFolds(),
                spec.embargoSec(),
                spec.slippageStressMultiplier(),
                spec.plateauPerturbRatio(),
                spec.minOosTrades(),
                spec.coreFiles(),
                spec.slotRelPath(),
                spec.slotSource(),
                spec.rawSetContent(),
                spec.mutatedParamKeys(),
                spec.paramBounds(),
                spec.snapshotCsvRelPath(),
                spec.generation()
        );
        if (spec.timeframe() != null && !spec.timeframe().isBlank()) {
            String tf = spec.timeframe().trim().toUpperCase(Locale.ROOT);
            if (Set.of("M1", "M5", "M10", "M15", "M30", "H1", "H4", "D1").contains(tf)) {
                job.timeframe = tf;
                job.name = "α-Rsi Gen " + spec.generation() + " · "
                        + (spec.eaName() != null ? spec.eaName() : "EA")
                        + " (" + job.symbol + " " + tf + ")";
            }
        }
        job.plateauFloorFitness = spec.plateauFloorFitness();
        job.skipPlateau = spec.skipPlateau();
        return job;
    }

    public BacktestJob enqueueAlphaRsiJob(
            String campaignId,
            String eaName,
            String eaPath,
            String symbol,
            long trainStartUtcMs,
            long validEndUtcMs,
            int wfaFolds,
            int embargoSec,
            List<String> coreFiles,
            String slotRelPath,
            String slotSource,
            String rawSetContent,
            int generation) {
        return enqueueAlphaRsiJob(
                campaignId, eaName, eaPath, symbol,
                trainStartUtcMs, 0L, 0L, validEndUtcMs,
                wfaFolds, embargoSec, 1.5, 0.10, 100,
                coreFiles, slotRelPath, slotSource, rawSetContent,
                List.of(), Map.of(), "", generation);
    }

    public BacktestJob enqueueAlphaRsiJob(
            String campaignId,
            String eaName,
            String eaPath,
            String symbol,
            long trainStartUtcMs,
            long trainEndUtcMs,
            long validStartUtcMs,
            long validEndUtcMs,
            int wfaFolds,
            int embargoSec,
            double slippageStressMultiplier,
            double plateauPerturbRatio,
            int minOosTrades,
            List<String> coreFiles,
            String slotRelPath,
            String slotSource,
            String rawSetContent,
            List<String> mutatedParamKeys,
            Map<String, Object> paramBounds,
            String snapshotCsvRelPath,
            int generation) {
        BacktestJob job = new BacktestJob();
        job.jobId = "mt5rsi_" + Long.toString(System.currentTimeMillis(), 36) + "_" + UUID.randomUUID().toString().substring(0, 4);
        job.jobType = "ALPHA_RSI_EVOLUTION";
        job.campaignId = campaignId != null ? campaignId : "";
        job.name = "α-Rsi Gen " + generation + " · " + (eaName != null ? eaName : "EA") + " (" + symbol + ")";
        job.eaName = eaName != null ? eaName : "AlphaRsiEA";
        job.eaPath = (eaPath != null && !eaPath.isBlank()) ? eaPath : "AlphaRsi\\Core\\AlphaRsiMain.ex5";
        job.strategyId = campaignId != null ? campaignId : "";
        job.symbol = normalizeBrokerSymbol(symbol);
        job.timeframe = "M1";
        job.fromDate = Instant.ofEpochMilli(trainStartUtcMs).atZone(ZoneOffset.UTC).toLocalDate().toString();
        job.toDate = Instant.ofEpochMilli(validEndUtcMs).atZone(ZoneOffset.UTC).toLocalDate().toString();
        job.trainEndDate = trainEndUtcMs > 0 ? Instant.ofEpochMilli(trainEndUtcMs).atZone(ZoneOffset.UTC).toLocalDate().toString() : "";
        job.validStartDate = validStartUtcMs > 0 ? Instant.ofEpochMilli(validStartUtcMs).atZone(ZoneOffset.UTC).toLocalDate().toString() : "";
        job.model = 4;
        job.executionMode = config.getDefaults().getExecutionMode();
        job.spread = config.getDefaults().getSpread();
        job.deposit = config.getDefaults().getDeposit();
        job.currency = config.getDefaults().getCurrency();
        job.leverage = config.getDefaults().getLeverage();
        job.forwardMode = 0;
        job.optimization = 0;
        job.visual = false;
        job.mockRun = false;
        job.liveCurve = false;
        job.archiveMode = "AUTO";
        job.coreFiles = coreFiles != null ? new ArrayList<>(coreFiles) : new ArrayList<>();
        job.trainStartUtcMs = trainStartUtcMs;
        job.trainEndUtcMs = trainEndUtcMs;
        job.validStartUtcMs = validStartUtcMs;
        job.validEndUtcMs = validEndUtcMs;
        job.wfaFolds = Math.max(1, wfaFolds);
        job.embargoSec = Math.max(0, embargoSec);
        job.slippageStressMultiplier = slippageStressMultiplier > 0 ? slippageStressMultiplier : 1.5;
        job.plateauPerturbRatio = plateauPerturbRatio > 0 ? plateauPerturbRatio : 0.10;
        job.minOosTrades = Math.max(1, minOosTrades);
        job.mutatedParamKeys = mutatedParamKeys != null ? new ArrayList<>(mutatedParamKeys) : new ArrayList<>();
        job.paramBounds = paramBounds != null ? new LinkedHashMap<>(paramBounds) : new LinkedHashMap<>();
        job.snapshotCsvRelPath = snapshotCsvRelPath != null ? snapshotCsvRelPath : "";
        job.liveDirGuards = config != null && config.getLiveDirGuards() != null
                ? new ArrayList<>(config.getLiveDirGuards()) : new ArrayList<>();
        job.slotRelPath = slotRelPath != null ? slotRelPath : "";
        job.slotSource = slotSource != null ? slotSource : "";
        job.rawSetContent = rawSetContent != null ? rawSetContent : "";
        job.status = "QUEUED";
        job.progressPct = 0;
        job.createdAtUtcMs = System.currentTimeMillis();
        job.logs.add("[" + utcNowShort() + "] α-Rsi 隔离四阶段进化任务已入队 (Model=4, WFA=" + job.wfaFolds
                + "折, Embargo=" + job.embargoSec + "s, Stress=" + job.slippageStressMultiplier
                + "x, Plateau=±" + Math.round(job.plateauPerturbRatio * 100) + "%)");

        synchronized (stateLock) {
            jobs.put(job.jobId, job);
            jobOrder.add(0, job.jobId);
            persistJobsHistoryLocked();
        }
        broadcast("MT5_BT_STATUS", Map.of("jobId", job.jobId, "status", job.status));
        return job;
    }

    public BacktestJob enqueueAlphaRsiHoldoutJob(
            String promotionId,
            String holdoutSlotId,
            String eaName,
            String eaPath,
            String symbol,
            long windowStartUtcMs,
            long windowEndUtcMs,
            List<String> coreFiles,
            String rawSetContent) {
        return enqueueAlphaRsiHoldoutJob(
                promotionId, holdoutSlotId, eaName, eaPath, symbol,
                windowStartUtcMs, windowEndUtcMs, coreFiles, rawSetContent, "", "");
    }

    public BacktestJob enqueueAlphaRsiHoldoutJob(
            String promotionId,
            String holdoutSlotId,
            String eaName,
            String eaPath,
            String symbol,
            long windowStartUtcMs,
            long windowEndUtcMs,
            List<String> coreFiles,
            String rawSetContent,
            String slotRelPath,
            String slotSource) {
        BacktestJob job = new BacktestJob();
        job.jobId = "mt5ho_" + Long.toString(System.currentTimeMillis(), 36) + "_" + UUID.randomUUID().toString().substring(0, 4);
        job.jobType = "ALPHA_RSI_HOLDOUT";
        job.promotionId = promotionId != null ? promotionId : "";
        job.holdoutSlotId = holdoutSlotId != null ? holdoutSlotId : "";
        job.name = "α-Rsi 一次性 HOLDOUT 盲测 · " + (eaName != null ? eaName : "EA") + " (" + symbol + ")";
        job.eaName = eaName != null ? eaName : "AlphaRsiEA";
        job.eaPath = (eaPath != null && !eaPath.isBlank()) ? eaPath : "AlphaRsi\\Core\\AlphaRsiMain.ex5";
        job.strategyId = promotionId != null ? promotionId : "";
        job.symbol = normalizeBrokerSymbol(symbol);
        job.timeframe = "M1";
        job.fromDate = Instant.ofEpochMilli(windowStartUtcMs).atZone(ZoneOffset.UTC).toLocalDate().toString();
        job.toDate = Instant.ofEpochMilli(windowEndUtcMs).atZone(ZoneOffset.UTC).toLocalDate().toString();
        job.model = 4;
        job.executionMode = config.getDefaults().getExecutionMode();
        job.spread = config.getDefaults().getSpread();
        job.deposit = config.getDefaults().getDeposit();
        job.currency = config.getDefaults().getCurrency();
        job.leverage = config.getDefaults().getLeverage();
        job.forwardMode = 0;
        job.optimization = 0;
        job.visual = false;
        job.mockRun = false;
        job.liveCurve = false;
        job.archiveMode = "AUTO";
        job.coreFiles = coreFiles != null ? new ArrayList<>(coreFiles) : new ArrayList<>();
        job.trainStartUtcMs = windowStartUtcMs;
        job.validEndUtcMs = windowEndUtcMs;
        job.liveDirGuards = config != null && config.getLiveDirGuards() != null
                ? new ArrayList<>(config.getLiveDirGuards()) : new ArrayList<>();
        job.rawSetContent = rawSetContent != null ? rawSetContent : "";
        job.slotRelPath = slotRelPath != null ? slotRelPath : "";
        job.slotSource = slotSource != null ? slotSource : "";
        job.status = "QUEUED";
        job.progressPct = 0;
        job.createdAtUtcMs = System.currentTimeMillis();
        job.logs.add("[" + utcNowShort() + "] α-Rsi 一次性 HOLDOUT 隔离盲测任务已入队 (Model=4, Slot=" + job.holdoutSlotId + ")");

        synchronized (stateLock) {
            jobs.put(job.jobId, job);
            jobOrder.add(0, job.jobId);
            persistJobsHistoryLocked();
        }
        broadcast("MT5_BT_STATUS", Map.of("jobId", job.jobId, "status", job.status));
        return job;
    }

    public BacktestJob cancelJob(String jobId) {
        synchronized (stateLock) {
            BacktestJob job = jobs.get(jobId);
            if (job == null) {
                throw new IllegalArgumentException("任务不存在: " + jobId);
            }
            if (jobTerminal(job) || "PARSING".equals(job.status)) {
                return job;
            }
            job.status = "CANCELLED";
            job.finishedAtUtcMs = System.currentTimeMillis();
            job.logs.add("[" + utcNowShort() + "] 任务已手动取消");
            AgentState agent = agents.get(job.agentId);
            if (agent != null && jobId.equals(agent.runningJobId)) agent.runningJobId = "";
            persistJobsHistoryLocked();
            broadcast("MT5_BT_STATUS", Map.of("jobId", job.jobId, "status", "CANCELLED"));
            return job;
        }
    }

    private void executeMockJob(String jobId) {
        BacktestJob job = jobs.get(jobId);
        if (job == null) return;
        try {
            synchronized (stateLock) {
                job.status = "RUNNING";
                job.startedAtUtcMs = System.currentTimeMillis();
                job.progressPct = 35;
                job.logs.add("[" + utcNowShort() + "] 本地模拟引擎正在生成逼真 MT5 回测交易序列...");
                persistJobsHistoryLocked();
            }
            broadcast("MT5_BT_STATUS", Map.of("jobId", jobId, "status", "RUNNING", "progressPct", 35));

            String syntheticJson = buildSyntheticMt5ReportJson(job);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("reportContent", syntheticJson);
            payload.put("reportFilename", job.eaName + "_" + job.symbol + "_" + job.timeframe + "_mock.json");
            payload.put("setContent", Mt5BacktestReportParser.serializeSetContent(job.parameters));
            completeJobFromAgent(jobId, payload);
        } catch (Exception ex) {
            log.warn("Mock MT5 backtest failed for {}: {}", jobId, ex.getMessage());
        }
    }

    // ==================== MANUAL & AUTO ARCHIVING ====================

    public Map<String, Object> importManualArchive(Map<String, Object> body) throws IOException {
        String reportText = extractPayloadText(body.get("reportContent"), body.get("reportBase64"));
        String setText = extractPayloadText(body.get("setContent"), body.get("setBase64"));
        if (reportText.isBlank()) {
            throw new IllegalArgumentException("回测报告内容不能为空（支持 MT5 HTML / XML / JSON 报告）");
        }
        Mt5BacktestArchiveStore.ArchiveRequest req = new Mt5BacktestArchiveStore.ArchiveRequest();
        req.name = str(body.get("name"), "");
        req.eaName = str(body.get("eaName"), "");
        req.eaPath = str(body.get("eaPath"), "");
        req.strategyId = str(body.get("strategyId"), "");
        req.symbol = str(body.get("symbol"), "");
        req.timeframe = str(body.get("timeframe"), "");
        req.versionTag = str(body.get("versionTag"), "");
        req.parentArchiveId = str(body.get("parentArchiveId"), "");
        req.notes = str(body.get("notes"), "");
        req.starred = boolVal(body.get("starred"), false);
        req.tags = readStringList(body.get("tags"));
        req.archiveMode = "MANUAL";
        req.source = "MANUAL_UPLOAD";
        req.reportText = reportText;
        req.reportFilename = str(body.get("reportFilename"), "mt5_report.html");
        req.setText = setText;
        req.eaSourceSnippet = str(body.get("eaSourceSnippet"), "");
        req.forceArchive = true;
        return archiveStore.ingestAndStoreArchive(req);
    }

    public Map<String, Object> autoIngestReport(Map<String, Object> body) throws IOException {
        if (!config.isAutoArchiveEnabled()) {
            return Map.of("ok", false, "skipped", true, "reason", "自动存档开关已关闭");
        }
        String reportText = extractPayloadText(body.get("reportContent"), body.get("reportBase64"));
        String setText = extractPayloadText(body.get("setContent"), body.get("setBase64"));
        if (reportText.isBlank()) {
            throw new IllegalArgumentException("自动入库报告内容不能为空");
        }
        Mt5BacktestArchiveStore.ArchiveRequest req = new Mt5BacktestArchiveStore.ArchiveRequest();
        req.name = str(body.get("name"), "");
        req.eaName = str(body.get("eaName"), "");
        req.eaPath = str(body.get("eaPath"), "");
        req.strategyId = str(body.get("strategyId"), "");
        req.symbol = str(body.get("symbol"), "");
        req.timeframe = str(body.get("timeframe"), "");
        req.notes = str(body.get("notes"), "由 Windows Agent / MQL5 自动归档");
        req.tags = readStringList(body.get("tags"));
        req.archiveMode = "AUTO";
        req.source = str(body.get("source"), "WATCHER_AUTO").toUpperCase(Locale.ROOT);
        req.reportText = reportText;
        req.reportFilename = str(body.get("reportFilename"), "auto_report.html");
        req.setText = setText;
        req.eaSourceSnippet = str(body.get("eaSourceSnippet"), "");
        req.forceArchive = false;
        return archiveStore.ingestAndStoreArchive(req);
    }

    public List<ArchiveSummary> listArchives(Map<String, String> query) {
        return archiveStore.listArchives(query);
    }

    public Map<String, Object> getArchiveDetail(String archiveId) throws IOException {
        return archiveStore.getArchiveDetail(archiveId);
    }

    /** Scoped metadata for Copilot; deliberately no path, dates, account values or trades. */
    public record CopilotArchiveFacts(int trades, Double winRate, Double profitFactor, Double drawdownPct) {}

    public CopilotArchiveFacts copilotArchiveFacts(String jobId, String symbol, String timeframe) {
        var job = jobs.get(jobId);
        if (job == null || !"COMPLETED".equals(job.status) || job.archiveId == null) return null;
        var archive = archiveIndex.get(job.archiveId);
        if (archive == null || archive.metrics == null || !Objects.equals(symbol, archive.symbol)
                || !Objects.equals(timeframe, archive.timeframe) || archive.metrics.totalTrades() <= 0) return null;
        var m = archive.metrics;
        return new CopilotArchiveFacts(m.totalTrades(), bounded(m.winRatePct() / 100.0, 1),
                bounded(m.profitFactor(), 100), bounded(m.maxEquityDrawdownPct(), 100));
    }

    private static Double bounded(double value, double max) {
        return Double.isFinite(value) && value >= 0 && value <= max ? value : null;
    }

    /** Fixed-path simulation on a completed job's saved archive; no terminal or config writes. */
    public Mt5ArchiveAnalytics.WhatIfResult simulateWhatIf(
            String jobId, Mt5ArchiveAnalytics.WhatIfFilter filter) throws IOException {
        return archiveStore.simulateWhatIf(requireJob(jobId), filter);
    }

    public Mt5ArchiveAnalytics.PortfolioResult analyzePortfolio(List<String> ids) throws IOException {
        return archiveStore.analyzePortfolio(ids);
    }

    public ArchiveSummary getArchiveSummary(String archiveId) {
        return archiveStore.requireArchive(archiveId);
    }

    public List<Mt5BacktestReportParser.TradeRecord> readAllArchiveTrades(String archiveId) {
        return archiveStore.readAllArchiveTrades(archiveId);
    }

    public Map<String, Object> getArchiveTrades(String archiveId, int page, int pageSize, String sideFilter, String outcomeFilter) {
        return archiveStore.getArchiveTrades(archiveId, page, pageSize, sideFilter, outcomeFilter);
    }

    public ArchiveSummary updateArchiveMetadata(String archiveId, Map<String, Object> body) throws IOException {
        return archiveStore.updateArchiveMetadata(archiveId, body);
    }

    public ArchiveSummary promoteToManualArchive(String archiveId, Map<String, Object> body) throws IOException {
        return archiveStore.promoteToManualArchive(archiveId, body);
    }

    public Map<String, Object> deleteArchive(String archiveId, boolean forceStarred) throws IOException {
        return archiveStore.deleteArchive(archiveId, forceStarred);
    }

    public byte[] exportArchiveZip(String archiveId) throws IOException {
        return exportArchiveZip(archiveId, "");
    }

    public byte[] exportArchiveZip(String archiveId, String jobId) throws IOException {
        ArchiveSummary summary = archiveStore.requireArchive(archiveId);
        String sourceJob = jobId.isBlank() ? summary.jobId : jobId;
        if (!jobId.isBlank() && !archiveId.equals(requireJob(jobId).archiveId)) {
            throw new IllegalArgumentException("任务与回测存档不匹配");
        }
        return archiveStore.exportArchiveZip(archiveId, sourceJob, reviewCoordinator::formatAiReviewMarkdown);
    }

    // ==================== AI REVIEW & A/B COMPARE ====================

    public Mt5BacktestAiService.ReviewExecutionResult runAiReview(
            String archiveId,
            String customFocus,
            String requestedModelId,
            boolean forceRefresh,
            AiAdvisorConfig aiConfig
    ) throws IOException {
        return reviewCoordinator.runAiReview(archiveId, customFocus, requestedModelId, forceRefresh, aiConfig);
    }

    public Map<String, Object> applyAiParamSuggestions(String archiveId, List<String> selectedParamNames) throws IOException {
        return reviewCoordinator.applyAiParamSuggestions(archiveId, selectedParamNames);
    }

    public Map<String, Object> compareArchives(List<String> archiveIds) throws IOException {
        return reviewCoordinator.compareArchives(archiveIds);
    }

    public Mt5BacktestAiService.CompareExecutionResult runAiCompare(
            List<String> archiveIds,
            String requestedModelId,
            AiAdvisorConfig aiConfig
    ) throws IOException {
        return reviewCoordinator.runAiCompare(archiveIds, requestedModelId, aiConfig);
    }

    // ==================== INTERNAL HELPERS ====================

    private void removeUnreferencedJobFiles(String jobId) {
        archiveStore.removeUnreferencedJobFiles(jobId);
    }

    private String buildSyntheticMt5ReportJson(BacktestJob job) {
        Random rng = new Random(Math.abs((job.jobId + job.symbol + job.timeframe).hashCode()));
        double deposit = job.deposit > 0 ? job.deposit : 10000.0;
        double bal = deposit;
        long startMs = Instant.now().minusSeconds(180L * 86400L).toEpochMilli();
        int totalTrades = 96 + rng.nextInt(48);

        List<Map<String, Object>> trades = new ArrayList<>();
        for (int i = 0; i < totalTrades; i++) {
            long openMs = startMs + (long) i * 36L * 3600_000L + rng.nextInt(12) * 3600_000L;
            boolean buy = rng.nextDouble() < 0.54;
            int utcHour = Instant.ofEpochMilli(openMs).atZone(ZoneOffset.UTC).getHour();
            // Intentionally make Rollover / Asia slightly weaker so AI diagnostics find real actionable insights
            double winProb = (utcHour >= 7 && utcHour < 20) ? 0.56 : 0.42;
            boolean win = rng.nextDouble() < winProb;
            double pnl = win ? (35.0 + rng.nextDouble() * 140.0) : -(30.0 + rng.nextDouble() * 115.0);
            if (!win && i % 27 == 0) pnl *= 2.4; // Occasional tail loss
            long holdMin = win ? (45 + rng.nextInt(180)) : (90 + rng.nextInt(320));
            long closeMs = openMs + holdMin * 60_000L;
            double comm = -3.5;
            double swap = holdMin > 240 ? -1.8 : 0.0;
            double net = round2(pnl + comm + swap);
            bal = round2(bal + net);
            double basePx = job.symbol.contains("XAU") ? 2620.0 : (job.symbol.contains("JPY") ? 151.5 : 1.085);
            double openPx = round2(basePx + rng.nextGaussian() * (basePx * 0.01));
            double closePx = round2(openPx + (buy ? 1 : -1) * (net / 100.0));

            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("ticket", 100001L + i);
            tr.put("symbol", job.symbol);
            tr.put("side", buy ? "BUY" : "SELL");
            tr.put("volume", 0.10);
            tr.put("openTimeUtcMs", openMs);
            tr.put("closeTimeUtcMs", closeMs);
            tr.put("openPrice", openPx);
            tr.put("closePrice", closePx);
            tr.put("commission", comm);
            tr.put("swap", swap);
            tr.put("profit", round2(pnl));
            tr.put("netProfit", net);
            tr.put("balanceAfter", bal);
            tr.put("comment", win ? "tp" : "sl");
            trades.add(tr);
        }

        List<Mt5BacktestReportParser.SetParamItem> params = job.parameters != null && !job.parameters.isEmpty()
                ? job.parameters
                : List.of(
                        new Mt5BacktestReportParser.SetParamItem("InpLots", "0.10", "0.05", "0.05", "0.30", false),
                        new Mt5BacktestReportParser.SetParamItem("InpStopLossPts", "320", "200", "40", "480", true),
                        new Mt5BacktestReportParser.SetParamItem("InpTakeProfitPts", "520", "320", "50", "800", true),
                        new Mt5BacktestReportParser.SetParamItem("InpMaxSpreadPts", "40", "20", "5", "60", false),
                        new Mt5BacktestReportParser.SetParamItem("InpMagicNumber", "1001", "", "", "", false)
                );

        List<Map<String, Object>> optPasses = new ArrayList<>();
        if (job.optimization > 0) {
            for (int sl = 200; sl <= 440; sl += 60) {
                for (int tp = 350; tp <= 750; tp += 100) {
                    double pfEst = round2(1.05 + rng.nextDouble() * 0.95);
                    double prof = round2((pfEst - 1.0) * 1800.0 - rng.nextDouble() * 200.0);
                    double dd = round2(6.5 + rng.nextDouble() * 14.0);
                    optPasses.add(Map.of(
                            "pass", optPasses.size() + 1,
                            "result", round2(prof / Math.max(1.0, dd)),
                            "profit", prof,
                            "expectedPayoff", round2(prof / totalTrades),
                            "profitFactor", pfEst,
                            "recoveryFactor", round2(prof / Math.max(100.0, deposit * dd / 100.0)),
                            "sharpeRatio", round2(0.4 + rng.nextDouble() * 1.9),
                            "equityDdPct", dd,
                            "trades", totalTrades,
                            "params", Map.of("InpStopLossPts", String.valueOf(sl), "InpTakeProfitPts", String.valueOf(tp))
                    ));
                }
            }
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("eaName", job.eaName);
        root.put("symbol", job.symbol);
        root.put("timeframe", job.timeframe);
        root.put("periodRange", job.fromDate + " ~ " + job.toDate);
        root.put("modelingMode", modelLabel(job.model) + " [Mock]");
        root.put("currency", job.currency);
        root.put("initialDeposit", deposit);
        root.put("hasForward", job.forwardMode > 0);
        root.put("forwardNetProfit", job.forwardMode > 0 ? round2((bal - deposit) * 0.28) : 0.0);
        root.put("forwardProfitFactor", job.forwardMode > 0 ? 1.32 : 0.0);
        root.put("parameters", params);
        root.put("trades", trades);
        root.put("optimizationPasses", optPasses);
        try {
            return JSON.writeValueAsString(root);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private Mt5BacktestConfig loadOrInitConfig() {
        try {
            if (configYamlPath != null && Files.exists(configYamlPath)) {
                String raw = Files.readString(configYamlPath, StandardCharsets.UTF_8);
                if (!raw.isBlank()) {
                    Mt5BacktestConfig c = YAML.readValue(raw, Mt5BacktestConfig.class);
                    if (c != null) {
                        c.normalize();
                        return c;
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to load {}: {}", configYamlPath, ex.getMessage());
        }
        Mt5BacktestConfig def = new Mt5BacktestConfig();
        def.normalize();
        try {
            saveYamlAtomic(configYamlPath, def);
        } catch (Exception ex) {
            log.warn("Failed to persist default MT5 backtest config to {}: {}", configYamlPath, ex.getMessage());
        }
        return def;
    }

    private void loadJobsHistory() {
        if (!Files.exists(jobsHistoryPath)) return;
        try {
            List<BacktestJob> list = JSON.readValue(jobsHistoryPath.toFile(), new TypeReference<>() {});
            if (list != null) {
                for (BacktestJob j : list) {
                    if (j != null && j.jobId != null) {
                        if ("PARSING".equals(j.status)) {
                            j.status = "RUNNING";
                        }
                        jobs.put(j.jobId, j);
                        jobOrder.add(j.jobId);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to read MT5 backtest jobs history: {}", ex.getMessage());
        }
    }

    private void persistJobsHistoryLocked() {
        try {
            Mt5BacktestArchiveStore.writeJsonAtomic(jobsHistoryPath, listJobs());
        } catch (IOException ex) {
            log.warn("Failed to persist MT5 backtest jobs history: {}", ex.getMessage());
        }
    }

    private void broadcast(String eventType, Map<String, Object> payload) {
        if (eventBus != null) {
            eventBus.publish(eventType, payload);
        }
    }

    private static void saveYamlAtomic(Path path, Object obj) throws IOException {
        if (path == null) return;
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        String yaml = YAML.writeValueAsString(obj);
        Path tmp = path.resolveSibling("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, yaml, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String extractPayloadText(Object plainObj, Object base64Obj) {
        if (base64Obj instanceof String b64 && !b64.isBlank()) {
            byte[] decoded = Base64.getDecoder().decode(plainBase64(b64));
            return Mt5BacktestReportParser.decodeSmartText(decoded);
        }
        return plainObj instanceof String s ? s : "";
    }

    private static String plainBase64(String b64) {
        String cleaned = b64.trim();
        int comma = cleaned.indexOf(',');
        return cleaned.startsWith("data:") && comma > 0 ? cleaned.substring(comma + 1) : cleaned;
    }

    private static List<Mt5BacktestReportParser.SetParamItem> parseParamsFromBody(Map<String, Object> body) {
        String setContent = extractPayloadText(body.get("setContent"), body.get("setBase64"));
        if (!setContent.isBlank()) {
            return Mt5BacktestReportParser.parseSetContent(setContent);
        }
        if (body.get("parameters") instanceof List<?> rawList) {
            return JSON.convertValue(rawList, new TypeReference<>() {});
        }
        return List.of();
    }

    private static String extractEaSimpleName(String eaPath) {
        if (eaPath == null || eaPath.isBlank()) return "MT5_EA";
        String norm = eaPath.replace('\\', '/');
        int slash = norm.lastIndexOf('/');
        String file = slash >= 0 ? norm.substring(slash + 1) : norm;
        return file.replaceAll("(?i)\\.(ex5|mq5)$", "");
    }

    private static String modelLabel(int model) {
        return switch (model) {
            case 0 -> "Every tick (0)";
            case 1 -> "1 minute OHLC (1)";
            case 2 -> "Open prices only (2)";
            case 3 -> "Math calculations (3)";
            default -> "Every tick based on real ticks (4)";
        };
    }

    private static String utcNowShort() {
        return Instant.now().toString().substring(11, 19);
    }

    static String str(Object o, String fallback) {
        if (o == null) return fallback;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? fallback : s;
    }

    static int intVal(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s && !s.isBlank()) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    static double doubleVal(Object o, double fallback) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof String s && !s.isBlank()) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    static boolean boolVal(Object o, boolean fallback) {
        if (o instanceof Boolean b) return b;
        if (o instanceof String s && !s.isBlank()) return Boolean.parseBoolean(s.trim());
        return fallback;
    }

    static List<String> readStringList(Object o) {
        if (o instanceof List<?> list) {
            return list.stream().filter(Objects::nonNull).map(String::valueOf).map(String::trim).filter(s -> !s.isEmpty()).toList();
        }
        if (o instanceof String s && !s.isBlank()) {
            return List.of(s.split(",")).stream().map(String::trim).filter(x -> !x.isEmpty()).toList();
        }
        return List.of();
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // ==================== DATA MODELS ====================

    private static final class AgentState {
        String agentId = "";
        String hostName = "";
        String version = "1.0.0";
        String mt5TerminalPath = "";
        String mt5DataDir = "";
        String runningJobId = "";
        List<String> watchDirs = List.of();
        List<String> discoveredExperts = List.of();
        List<String> discoveredPresets = List.of();
        long lastHeartbeatUtcMs = 0L;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BacktestJob {
        public String jobId;
        public String name;
        public String eaName;
        public String eaPath;
        public String strategyId;
        public String symbol;
        public String timeframe;
        public String fromDate;
        public String toDate;
        public int model;
        public int executionMode;
        public int spread;
        public double deposit;
        public String currency;
        public String leverage;
        public int forwardMode;
        public String forwardDate;
        public int optimization;
        public int optimizationCriterion;
        public boolean visual;
        public boolean mockRun;
        public boolean liveCurve;
        public int sampleIntervalSec = 60;
        public BrokerTimeZoneMode curveTimeZoneMode = BrokerTimeZoneMode.US_DST_EET;
        public int curveFixedOffsetHours = 2;
        public String curveZoneId = "Europe/Helsinki";
        public String archiveMode;
        public String parentArchiveId;
        public String notes;
        public List<String> tags = new ArrayList<>();
        public List<Mt5BacktestReportParser.SetParamItem> parameters = new ArrayList<>();
        public String status;
        public int progressPct;
        public String agentId = "";
        public String archiveId = "";
        public String errorMessage = "";
        public long createdAtUtcMs;
        public long startedAtUtcMs;
        public long finishedAtUtcMs;
        public List<String> logs = new ArrayList<>();
        public String jobType = "STANDARD";
        public String campaignId = "";
        public String trialId = "";
        public String promotionId = "";
        public String holdoutSlotId = "";
        public List<String> coreFiles = new ArrayList<>();
        public long trainStartUtcMs;
        public long trainEndUtcMs;
        public long validStartUtcMs;
        public long validEndUtcMs;
        public String trainEndDate = "";
        public String validStartDate = "";
        public int wfaFolds;
        public int embargoSec;
        public double slippageStressMultiplier = 1.5;
        public double plateauPerturbRatio = 0.10;
        public Double plateauFloorFitness;
        public boolean skipPlateau = false;
        public int minOosTrades = 100;
        public List<String> mutatedParamKeys = new ArrayList<>();
        public Map<String, Object> paramBounds = new LinkedHashMap<>();
        public String snapshotCsvRelPath = "";
        public List<String> liveDirGuards = new ArrayList<>();
        public String slotRelPath = "";
        public String slotSource = "";
        public String rawSetContent = "";
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ArchiveSummary {
        public String archiveId;
        public String name;
        public String versionTag = "";
        public String eaName;
        public String eaPath = "";
        public String strategyId = "";
        public String symbol;
        public String timeframe;
        public String periodRange = "";
        public String modelingMode = "";
        public String currency = "USD";
        public String formatDetected = "MT5_HTML";
        public String archiveMode = "MANUAL";  // MANUAL | AUTO
        public String source = "MANUAL_UPLOAD"; // MANUAL_UPLOAD | AGENT_RUN | WATCHER_AUTO | MQL5_HOOK
        public String status = "ARCHIVED";     // ARCHIVED | STAGING
        public boolean starred = false;
        public String jobId = "";
        public String parentArchiveId = "";
        public String notes = "";
        public List<String> tags = new ArrayList<>();
        public String contentSha256 = "";
        public long createdAtUtcMs;
        public boolean hasForward = false;
        public double forwardNetProfit = 0.0;
        public double forwardProfitFactor = 0.0;
        public boolean hasOptimizationPasses = false;
        public int optimizationPassCount = 0;
        public boolean hasEaSnippet = false;
        public Mt5BacktestReportParser.BacktestMetrics metrics;
        public double monteCarloDd95Pct = 0.0;
        public int alpharsixMatchedTrades = 0;
        public int aiReviewCount = 0;
        public String latestAiGrade = "";
        public String latestAiOverfittingRisk = "";
        public String latestAiLiveReadiness = "";
        public String latestAiSummary = "";
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Mt5BacktestConfig {
        private boolean autoArchiveEnabled = true;
        private boolean autoArchiveFromAgentRuns = true;
        private boolean autoArchiveFromWatcher = true;
        private int autoArchiveMinTrades = 10;
        private double autoArchiveMinProfitFactor = 0.0;
        private boolean autoTriggerAiReview = false;
        private int maxAutoArchivesRetained = 200;
        private int curveSampleIntervalSec = 60;
        private BrokerTimeZoneMode curveTimeZoneMode = BrokerTimeZoneMode.US_DST_EET;
        private int curveFixedOffsetHours = 2;
        private String curveZoneId = "Europe/Helsinki";
        private int autoArchiveRetentionDays = 180;
        private int agentHeartbeatTimeoutSec = 30;
        private String agentToken = "";
        private List<String> liveDirGuards = new ArrayList<>();
        private TesterDefaults defaults = new TesterDefaults();

        public void normalize() {
            if (autoArchiveMinTrades < 0) autoArchiveMinTrades = 0;
            if (autoArchiveMinProfitFactor < 0) autoArchiveMinProfitFactor = 0.0;
            if (maxAutoArchivesRetained < 10) maxAutoArchivesRetained = 10;
            if (curveSampleIntervalSec < 1) curveSampleIntervalSec = 60;
            if (agentHeartbeatTimeoutSec < 5) agentHeartbeatTimeoutSec = 5;
            if (agentToken == null) agentToken = "";
            if (liveDirGuards == null) liveDirGuards = new ArrayList<>();
            if (defaults == null) defaults = new TesterDefaults();
        }

        public boolean isAutoArchiveEnabled() { return autoArchiveEnabled; }
        public void setAutoArchiveEnabled(boolean v) { this.autoArchiveEnabled = v; }
        public boolean isAutoArchiveFromAgentRuns() { return autoArchiveFromAgentRuns; }
        public void setAutoArchiveFromAgentRuns(boolean v) { this.autoArchiveFromAgentRuns = v; }
        public boolean isAutoArchiveFromWatcher() { return autoArchiveFromWatcher; }
        public void setAutoArchiveFromWatcher(boolean v) { this.autoArchiveFromWatcher = v; }
        public int getAutoArchiveMinTrades() { return autoArchiveMinTrades; }
        public void setAutoArchiveMinTrades(int v) { this.autoArchiveMinTrades = v; }
        public double getAutoArchiveMinProfitFactor() { return autoArchiveMinProfitFactor; }
        public void setAutoArchiveMinProfitFactor(double v) { this.autoArchiveMinProfitFactor = v; }
        public boolean isAutoTriggerAiReview() { return autoTriggerAiReview; }
        public void setAutoTriggerAiReview(boolean v) { this.autoTriggerAiReview = v; }
        public int getMaxAutoArchivesRetained() { return maxAutoArchivesRetained; }
        public int getCurveSampleIntervalSec() { return curveSampleIntervalSec; }
        public void setCurveSampleIntervalSec(int v) { this.curveSampleIntervalSec = v; }
        public BrokerTimeZoneMode getCurveTimeZoneMode() { return curveTimeZoneMode; }
        public void setCurveTimeZoneMode(BrokerTimeZoneMode v) { this.curveTimeZoneMode = v; }
        public int getCurveFixedOffsetHours() { return curveFixedOffsetHours; }
        public void setCurveFixedOffsetHours(int v) { this.curveFixedOffsetHours = v; }
        public String getCurveZoneId() { return curveZoneId; }
        public void setCurveZoneId(String v) { this.curveZoneId = v; }
        public void setMaxAutoArchivesRetained(int v) { this.maxAutoArchivesRetained = v; }
        public int getAutoArchiveRetentionDays() { return autoArchiveRetentionDays; }
        public void setAutoArchiveRetentionDays(int v) { this.autoArchiveRetentionDays = v; }
        public int getAgentHeartbeatTimeoutSec() { return agentHeartbeatTimeoutSec; }
        public void setAgentHeartbeatTimeoutSec(int v) { this.agentHeartbeatTimeoutSec = v; }
        public String getAgentToken() { return agentToken; }
        public void setAgentToken(String v) { this.agentToken = v == null ? "" : v.trim(); }
        public List<String> getLiveDirGuards() { return liveDirGuards; }
        public void setLiveDirGuards(List<String> v) { this.liveDirGuards = v == null ? new ArrayList<>() : new ArrayList<>(v); }
        public TesterDefaults getDefaults() { return defaults; }
        public void setDefaults(TesterDefaults v) { this.defaults = v == null ? new TesterDefaults() : v; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TesterDefaults {
        private String symbol = "XAUUSD";
        private String timeframe = "H1";
        private int model = 4;
        private double deposit = 10000.0;
        private String currency = "USD";
        private String leverage = "1:100";
        private int executionMode = 0;
        private int spread = 0;
        private int forwardMode = 0;
        private int optimization = 0;
        private int optimizationCriterion = 6;
        private boolean visual = false;

        public String getSymbol() { return symbol; }
        public void setSymbol(String v) { this.symbol = v == null || v.isBlank() ? "XAUUSD" : v.trim().toUpperCase(Locale.ROOT); }
        public String getTimeframe() { return timeframe; }
        public void setTimeframe(String v) { this.timeframe = v == null || v.isBlank() ? "H1" : v.trim().toUpperCase(Locale.ROOT); }
        public int getModel() { return model; }
        public void setModel(int v) { this.model = v; }
        public double getDeposit() { return deposit; }
        public void setDeposit(double v) { this.deposit = v > 0 ? v : 10000.0; }
        public String getCurrency() { return currency; }
        public void setCurrency(String v) { this.currency = v == null || v.isBlank() ? "USD" : v.trim().toUpperCase(Locale.ROOT); }
        public String getLeverage() { return leverage; }
        public void setLeverage(String v) { this.leverage = v == null || v.isBlank() ? "1:100" : v.trim(); }
        public int getExecutionMode() { return executionMode; }
        public void setExecutionMode(int v) { this.executionMode = v; }
        public int getSpread() { return spread; }
        public void setSpread(int v) { this.spread = Math.max(0, v); }
        public int getForwardMode() { return forwardMode; }
        public void setForwardMode(int v) { this.forwardMode = Math.max(0, v); }
        public int getOptimization() { return optimization; }
        public void setOptimization(int v) { this.optimization = Math.max(0, v); }
        public int getOptimizationCriterion() { return optimizationCriterion; }
        public void setOptimizationCriterion(int v) { this.optimizationCriterion = Math.max(0, v); }
        public boolean isVisual() { return visual; }
        public void setVisual(boolean v) { this.visual = v; }
    }
}
