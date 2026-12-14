package com.quant.alpharsix.backtest.scheduler;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.SchedulerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Quartz Job that periodically probes all enabled K-line data sources and triggers
 * automatic failover switching when autoSwitchEnabled is active.
 */
@DisallowConcurrentExecution
public final class DataSourceHealthCheckJob implements Job {
    private static final Logger log = LoggerFactory.getLogger(DataSourceHealthCheckJob.class);

    @Override
    public void execute(JobExecutionContext context) {
        try {
            SchedulerContext schedCtx = context.getScheduler().getContext();
            Object raw = schedCtx.get(LiveMarketSyncJob.CTX_OWNER_KEY);
            if (raw instanceof LiveMarketSyncScheduler owner) {
                owner.runHealthCheckCycle();
            }
        } catch (Exception ex) {
            log.warn("Unexpected error inside DataSourceHealthCheckJob: {}", ex.getMessage());
        }
    }
}
