package com.quant.alpharsix.ai.config;

/**
 * Distinct AI invocation scenarios allowing per-task model routing
 * (e.g., fast/low-latency model for alpharsix review, stronger reasoning model for session briefings).
 */
public enum AiTaskType {
    /** Gray-zone alpharsix secondary review & on-demand chart bar diagnosis (low latency). */
    ALPHARSIX_REVIEW,
    /** Economic calendar / macro news semantic impact assessment. */
    NEWS_IMPACT,
    /** Asia / London / New York session briefing generation (long-timeout synthesis). */
    SESSION_BRIEFING,
    /** MT5 EA backtest archive deep review & parameter optimization advice. */
    MT5_BACKTEST_REVIEW
}
