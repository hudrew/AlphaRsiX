package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Mutable execution record for an asynchronous multi-symbol backtest task.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class BacktestTaskRecord {
    public String taskId;
    public List<String> symbols = List.of();
    public String sourceMode;
    public String aiMode;
    public int demoHours;
    public int threads;
    public long createdAtUtcMs = System.currentTimeMillis();
    public volatile String status = "QUEUED";
    public volatile String runId;
    public volatile String configHash;
    public volatile String inputFingerprint;
    public volatile long startedAtUtcMs;
    public volatile long finishedAtUtcMs;
    public volatile String errorMessage;
    public List<String> logs = new CopyOnWriteArrayList<>();

    public BacktestTaskRecord() {}

    public BacktestTaskRecord(String taskId, List<String> symbols, String sourceMode, String aiMode, int demoHours, int threads) {
        this.taskId = taskId;
        this.symbols = symbols;
        this.sourceMode = sourceMode;
        this.aiMode = aiMode;
        this.demoHours = demoHours;
        this.threads = threads;
    }

    @JsonIgnore
    public boolean isTerminal() {
        return "COMPLETED".equals(status) || "FAILED".equals(status) || "INTERRUPTED".equals(status);
    }

    public void appendLog(String msg) {
        logs.add("[" + Instant.now().toString().substring(11, 19) + " UTC] " + msg);
    }
}
