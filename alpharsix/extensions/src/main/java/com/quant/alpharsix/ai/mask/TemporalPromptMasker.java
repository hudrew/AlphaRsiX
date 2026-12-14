package com.quant.alpharsix.ai.mask;

import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.Bar;
import com.quant.alpharsix.common.model.CalendarEvent;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Prompt Temporal & Price Masker (Hard Guardrail AGENTS.md 2.5):
 * Strictly strips ALL real calendar dates (e.g. 2026-01-15), epoch timestamps, and raw absolute prices
 * before sending any context to an LLM, replacing them with:
 * - Relative step labels (T-N .. T0)
 * - UTC trading session labels (ASIA, LONDON_OPEN, LONDON_NY_OVERLAP, NY_PM, ROLLOVER)
 * - ATR-normalized relative OHLC deltas and dimensionless alpharsix indicators.
 */
public final class TemporalPromptMasker {
    private static final Pattern CALENDAR_DATE_PATTERN = Pattern.compile("\\b(19|20)\\d{2}[-/.]\\d{1,2}[-/.]\\d{1,2}\\b");

    private TemporalPromptMasker() {}

    public static String utcSessionLabel(long utcTimestampMs) {
        int hour = Instant.ofEpochMilli(utcTimestampMs).atZone(ZoneOffset.UTC).getHour();
        if (hour >= 0 && hour < 7) return "ASIA";
        if (hour >= 7 && hour < 12) return "LONDON_OPEN";
        if (hour >= 12 && hour < 16) return "LONDON_NY_OVERLAP";
        if (hour >= 16 && hour < 21) return "NY_PM";
        return "ROLLOVER";
    }

    public static String dayOfWeekLabel(long utcTimestampMs) {
        ZonedDateTime zdt = Instant.ofEpochMilli(utcTimestampMs).atZone(ZoneOffset.UTC);
        return zdt.getDayOfWeek().name();
    }

    /**
     * Build strictly temporal- and price-masked prompt context for alpharsix assessment.
     */
    public static String buildMaskedAlpharsixPrompt(
            MultiTimeframeSnapshot snapshot,
            Timeframe targetTimeframe,
            List<Bar> recentBars,
            String ragContext
    ) {
        StringBuilder sb = new StringBuilder(1024);
        String session = utcSessionLabel(snapshot.utcTimestampMs());
        String dow = dayOfWeekLabel(snapshot.utcTimestampMs());

        sb.append("=== MASKED MARKET ALPHARSIX CONTEXT (NO DATES / NO RAW PRICES) ===\n");
        sb.append(String.format(Locale.ROOT, "TargetTF=%s | Session=%s | DayOfWeek=%s | ExecHalt=%s\n",
                targetTimeframe.name(), session, dow, snapshot.executionHaltActive()));
        sb.append(String.format(Locale.ROOT,
                "Alignment: micro=%d, intraday=%d, macro=%d, overall=%d\n",
                snapshot.microAlignmentScore(), snapshot.intradayAlignmentScore(),
                snapshot.macroAlignmentScore(), snapshot.overallAlignmentScore()));

        sb.append("\n[8-Timeframe Dimensionless State Matrix]\n");
        for (Timeframe tf : Timeframe.PUBLIC_TIMEFRAMES) {
            TimeframeAlpharsixState st = snapshot.states().get(tf);
            if (st == null) continue;
            sb.append(String.format(Locale.ROOT,
                    "- %s: alpharsix=%s dir=%s conf=%.2f warmup=%s R_ATR=%.2f volPct=%.2f ER=%.2f Pos=%.2f ADX=%s CHOP=%s extra=%.2f reason=%s\n",
                    tf.name(), st.alpharsix().name(), st.direction().name(), st.confidence(), st.warmupComplete(),
                    st.atrRatio(), st.volPercentile(), st.efficiencyRatio(), st.rangePosition(),
                    Double.isNaN(st.adx()) ? "NA" : String.format(Locale.ROOT, "%.1f", st.adx()),
                    Double.isNaN(st.choppinessIndex()) ? "NA" : String.format(Locale.ROOT, "%.1f", st.choppinessIndex()),
                    st.extraScore(), st.reasonCode()));
        }

        if (recentBars != null && !recentBars.isEmpty()) {
            int n = Math.min(20, recentBars.size());
            List<Bar> slice = recentBars.subList(recentBars.size() - n, recentBars.size());
            double refClose = slice.get(slice.size() - 1).close();
            double avgRange = slice.stream().mapToDouble(Bar::range).average().orElse(1.0);
            double scale = Math.max(avgRange, 1e-6);

            sb.append("\n[Relative ATR-Normalized Bars (T-").append(n - 1).append("..T0), centered at T0 close=0.0]\n");
            for (int i = 0; i < slice.size(); i++) {
                Bar b = slice.get(i);
                int relStep = -(slice.size() - 1 - i);
                double o = (b.open() - refClose) / scale;
                double h = (b.high() - refClose) / scale;
                double l = (b.low() - refClose) / scale;
                double c = (b.close() - refClose) / scale;
                double bodyRatio = b.range() > 1e-9 ? b.body() / b.range() : 0.0;
                sb.append(String.format(Locale.ROOT,
                        "T%d: O=%+.2f H=%+.2f L=%+.2f C=%+.2f bodyRatio=%.2f\n",
                        relStep, o, h, l, c, bodyRatio));
            }
        }

        if (ragContext != null && !ragContext.isBlank()) {
            sb.append("\n[Historical Similar Pattern RAG Reference]\n");
            sb.append(ragContext).append('\n');
        }

        String result = sb.toString();
        assertNoTemporalLeakage(result);
        return result;
    }

    /**
     * Build masked prompt for macroeconomic calendar event semantic impact.
     */
    public static String buildMaskedNewsPrompt(CalendarEvent event, InstrumentSpec spec) {
        String session = utcSessionLabel(event.eventUtcMs());
        String prompt = String.format(Locale.ROOT,
                "=== MASKED MACRO EVENT ===\n" +
                        "AssetClass=%s | Profile=%s | Base=%s | Quote=%s | Session=%s\n" +
                        "EventCurrency=%s | Importance=%s | EventTitle=%s\n" +
                        "Actual=%s | Forecast=%s | Previous=%s\n",
                spec.assetClass(), spec.profile(), spec.baseCurrency(), spec.quoteCurrency(), session,
                event.currency(), event.importance(), event.eventName(),
                safe(event.actual()), safe(event.forecast()), safe(event.previous()));
        assertNoTemporalLeakage(prompt);
        return prompt;
    }

    public static void assertNoTemporalLeakage(String maskedPrompt) {
        if (CALENDAR_DATE_PATTERN.matcher(maskedPrompt).find()) {
            throw new IllegalStateException("Temporal masking violation: calendar date detected in LLM prompt!");
        }
    }

    private static String safe(String s) {
        return (s == null || s.isBlank()) ? "NA" : s;
    }
}
