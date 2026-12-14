package com.quant.alpharsix.backtest.scheduler;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.SchedulerContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Quartz Job that executes one live market sync + 8-timeframe engine refresh cycle.
 * Annotated with {@link DisallowConcurrentExecution} so overlapping ticks never collide.
 */
@DisallowConcurrentExecution
public final class LiveMarketSyncJob implements Job {
    private static final Logger log = LoggerFactory.getLogger(LiveMarketSyncJob.class);
    static final String CTX_OWNER_KEY = "liveMarketSyncScheduler";

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        try {
            SchedulerContext schedCtx = context.getScheduler().getContext();
            Object raw = schedCtx.get(CTX_OWNER_KEY);
            if (!(raw instanceof LiveMarketSyncScheduler owner)) {
                log.warn("LiveMarketSyncScheduler missing in Quartz SchedulerContext; skipping execution");
                return;
            }
            String triggerKind = context.getTrigger().getKey().getName();
            owner.runJobCycle(triggerKind);
        } catch (Exception ex) {
            log.error("Unexpected error inside LiveMarketSyncJob", ex);
        }
    }
}
