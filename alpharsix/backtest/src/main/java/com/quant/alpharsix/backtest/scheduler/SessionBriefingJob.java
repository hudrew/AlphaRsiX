package com.quant.alpharsix.backtest.scheduler;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.SchedulerException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Embedded Quartz Job that automatically generates and optionally pushes
 * Asia / London / New York session briefings before each major trading session opens.
 */
@DisallowConcurrentExecution
public final class SessionBriefingJob implements Job {
    private static final Logger log = LoggerFactory.getLogger(SessionBriefingJob.class);
    public static final String DATA_SESSION_KEY = "sessionCode";

    @Override
    public void execute(JobExecutionContext context) {
        try {
            Object ownerObj = context.getScheduler().getContext().get(LiveMarketSyncJob.CTX_OWNER_KEY);
            if (!(ownerObj instanceof LiveMarketSyncScheduler owner)) {
                log.warn("SessionBriefingJob executed without scheduler owner in context");
                return;
            }
            String sessionCode = context.getMergedJobDataMap().getString(DATA_SESSION_KEY);
            owner.runBriefingCycle(sessionCode == null || sessionCode.isBlank() ? "AUTO" : sessionCode);
        } catch (SchedulerException ex) {
            log.error("Failed to read Quartz scheduler context in SessionBriefingJob", ex);
        }
    }
}
