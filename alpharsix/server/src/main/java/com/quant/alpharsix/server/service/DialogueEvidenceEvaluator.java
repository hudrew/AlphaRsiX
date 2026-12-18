package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.service.DialogueTickReplay.Trigger;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Pure calculation for an already-admitted research cohort. Never authorizes access or promotion. */
public final class DialogueEvidenceEvaluator {
    private static final long DAY = 86_400_000;
    private static final Set<String> BANDS = Set.of("LOW", "MID", "HIGH");
    private static final Set<String> DIRECTIONS = Set.of("LONG", "SHORT");
    private static final int MAX_ROWS = 100_000;

    private DialogueEvidenceEvaluator() {}

    public record Candidate(String band, double thresholdUsd) {
        public Candidate {
            if (band == null || !BANDS.contains(band)) throw new IllegalArgumentException("Invalid candidate band");
            cents(thresholdUsd);
        }
    }

    /** Half-open UTC calendar-day partitions; a holding may end exactly at the next boundary. */
    public record Window(long fromUtcMs, long toUtcMs) {
        public Window {
            if (fromUtcMs <= 0 || toUtcMs <= fromUtcMs || fromUtcMs % DAY != 0 || toUtcMs % DAY != 0) {
                throw new IllegalArgumentException("Expected UTC day-aligned window");
            }
        }

        boolean includes(long instant) { return instant >= fromUtcMs && instant < toUtcMs; }
    }

    public record Plan(Window train, Window validation, Window holdout, List<Candidate> candidates,
                       double ordinaryThresholdUsd, int signalMaxAgeMs, int minDays, int minOpportunities,
                       int minAccepted, boolean costsVerified) {
        public Plan {
            if (train == null || validation == null || holdout == null || train.toUtcMs > validation.fromUtcMs
                    || validation.toUtcMs > holdout.fromUtcMs || candidates == null || candidates.isEmpty()
                    || candidates.size() > 60 || signalMaxAgeMs < 1 || signalMaxAgeMs > 30_000 || minDays < 10
                    || minOpportunities < 30 || minAccepted < 10 || minAccepted > minOpportunities) {
                throw new IllegalArgumentException("Invalid preregistered evidence plan");
            }
            candidates = candidates.stream().sorted(Comparator.comparing(Candidate::band)
                    .thenComparingDouble(Candidate::thresholdUsd)).toList();
            if (Set.copyOf(candidates).size() != candidates.size()) throw new IllegalArgumentException("Duplicate candidates");
            cents(ordinaryThresholdUsd);
        }
    }

    /** Ordered baseline entry manifest from the fixed EA version, separate from its realized net outcomes. */
    public record ExpectedEntry(String id, long entryUtcMs, String direction) {}
    public record Opportunity(String id, long entryUtcMs, long closeUtcMs, String direction, double netUsd) {}

    /** Means over the same opportunity universe; lower bounds are conservative UTC-day diagnostics, not approvals. */
    public record Score(int utcDays, int opportunities, int ordinaryAccepted, int candidateAccepted,
                        int ordinaryAcceptedDays, int candidateAcceptedDays, double baselineMeanUsd, double ordinaryMeanUsd, double candidateMeanUsd,
                        Double lowerVsBaselineUsd, Double lowerVsOrdinaryUsd) {}

    public static final class Selection {
        private final Plan plan;
        private final String disposition;
        private final Candidate candidate;
        private final Score training;
        private final Score validation;

        private Selection(Plan plan, String disposition, Candidate candidate, Score training, Score validation) {
            this.plan = plan;
            this.disposition = disposition;
            this.candidate = candidate;
            this.training = training;
            this.validation = validation;
        }

        public String disposition() { return disposition; }
        public Candidate candidate() { return candidate; }
        public Score training() { return training; }
        public Score validation() { return validation; }
    }

    public static Selection select(Plan plan, List<Trigger> triggers, List<ExpectedEntry> expected,
                                   List<Opportunity> opportunities) {
        if (!plan.costsVerified) return new Selection(plan, "COSTS_UNVERIFIED", null, null, null);
        validateCohort(List.of(plan.train, plan.validation), triggers, expected, opportunities);
        Candidate chosen = null;
        Score training = null;
        // No VALID event, outcome, or return is consulted in either ranking or tie-breaking.
        for (var candidate : plan.candidates) {
            var score = score(plan, plan.train, candidate, triggers, opportunities);
            if (!enough(plan, score)) continue;
            if (training == null || merit(score) > merit(training)) {
                chosen = candidate;
                training = score;
            }
        }
        if (chosen == null) return new Selection(plan, "INSUFFICIENT_EVIDENCE", null, null, null);
        Score validation = score(plan, plan.validation, chosen, triggers, opportunities);
        String state = !enough(plan, validation) ? "INSUFFICIENT_EVIDENCE"
                : supports(training) && supports(validation) ? "REVIEW_CANDIDATE" : "INCONCLUSIVE";
        return new Selection(plan, state, chosen, training, validation);
    }

    /** The caller must enforce separate blind-data access, once-only use and reviewer consent. */
    public static Score compareHoldout(Plan plan, Selection selection, List<Trigger> triggers,
                                       List<ExpectedEntry> expected, List<Opportunity> opportunities) {
        if (!plan.costsVerified || selection == null || !plan.equals(selection.plan)
                || !"REVIEW_CANDIDATE".equals(selection.disposition)) {
            throw new IllegalArgumentException("Holdout requires a frozen candidate with supporting validation");
        }
        return compareFrozenHoldout(plan, selection.candidate, triggers, expected, opportunities);
    }

    /** Offline computation for an externally authenticated frozen candidate; does not verify approvals or IO. */
    public static Score compareFrozenHoldout(Plan plan, Candidate candidate, List<Trigger> triggers,
                                             List<ExpectedEntry> expected, List<Opportunity> opportunities) {
        if (!plan.costsVerified || candidate == null || !plan.candidates.contains(candidate)) {
            throw new IllegalArgumentException("Holdout requires verified costs and a preregistered frozen candidate");
        }
        validateCohort(List.of(plan.holdout), triggers, expected, opportunities);
        return score(plan, plan.holdout, candidate, triggers, opportunities);
    }

    /** This only interprets statistical diagnostics. It never grants export or deployment rights. */
    public static String disposition(Plan plan, Score score) {
        if (!plan.costsVerified) return "COSTS_UNVERIFIED";
        if (!enough(plan, score)) return "INSUFFICIENT_EVIDENCE";
        return supports(score) ? "REVIEW_CANDIDATE" : "INCONCLUSIVE";
    }

    private static double merit(Score score) {
        return score.candidateMeanUsd - Math.max(score.ordinaryMeanUsd, score.baselineMeanUsd);
    }

    private static boolean enough(Plan p, Score s) {
        return s.utcDays >= p.minDays && s.opportunities >= p.minOpportunities
                && s.ordinaryAccepted >= p.minAccepted && s.candidateAccepted >= p.minAccepted
                && s.ordinaryAcceptedDays >= p.minDays && s.candidateAcceptedDays >= p.minDays;
    }

    private static boolean supports(Score score) {
        return score.candidateMeanUsd > 0 && merit(score) > 0 && score.lowerVsBaselineUsd != null && score.lowerVsBaselineUsd > 0
                && score.lowerVsOrdinaryUsd != null && score.lowerVsOrdinaryUsd > 0;
    }

    private static void validateCohort(List<Window> windows, List<Trigger> triggers, List<ExpectedEntry> expected,
                                       List<Opportunity> outcomes) {
        if (expected == null || outcomes == null || triggers == null || expected.size() > MAX_ROWS
                || outcomes.size() != expected.size() || triggers.size() > 10 * MAX_ROWS) {
            throw new IllegalArgumentException("Missing, mismatched or oversized cohort");
        }
        var ids = new HashSet<String>();
        long previousClose = 0;
        for (int i = 0; i < expected.size(); i++) {
            var entry = expected.get(i);
            var result = outcomes.get(i);
            var partition = entry == null ? null : containing(windows, entry.entryUtcMs);
            if (entry == null || result == null || entry.id == null || entry.id.isBlank() || !ids.add(entry.id)
                    || partition == null || entry.direction == null || !DIRECTIONS.contains(entry.direction)
                    || !entry.id.equals(result.id) || entry.entryUtcMs != result.entryUtcMs
                    || !entry.direction.equals(result.direction) || result.closeUtcMs <= result.entryUtcMs
                    || result.closeUtcMs > partition.toUtcMs || result.entryUtcMs < previousClose
                    || !Double.isFinite(result.netUsd) || Math.abs(result.netUsd) > 1_000_000) {
                throw new IllegalArgumentException("Cohort mismatch, non-finite result, or overlapping holding at " + i);
            }
            previousClose = result.closeUtcMs;
        }
        long previousTrigger = 0;
        for (var t : triggers) {
            if (t == null || containing(windows, t.triggerUtcMs()) == null || t.triggerUtcMs() < previousTrigger
                    || t.band() == null || !BANDS.contains(t.band())
                    || t.direction() == null || !DIRECTIONS.contains(t.direction())) {
                throw new IllegalArgumentException("Invalid or out-of-partition causal trigger");
            }
            cents(t.thresholdUsd());
            previousTrigger = t.triggerUtcMs();
        }
    }

    private static Window containing(List<Window> windows, long time) {
        for (var window : windows) if (window.includes(time)) return window;
        return null;
    }

    private static Score score(Plan p, Window window, Candidate selected, List<Trigger> triggers, List<Opportunity> outcomes) {
        double ordinaryThreshold = p.ordinaryThresholdUsd;
        double selectedThreshold = selected.thresholdUsd;
        Map<String, Long> latestOrdinary = new HashMap<>();
        Map<String, Long> latestSelected = new HashMap<>();
        Map<Long, DayTotals> days = new TreeMap<>();
        int cursor = 0;
        var sums = new DayTotals();
        for (var entry : outcomes) {
            if (!window.includes(entry.entryUtcMs)) continue;
            while (cursor < triggers.size() && triggers.get(cursor).triggerUtcMs() < entry.entryUtcMs) {
                var trigger = triggers.get(cursor++);
                if (!window.includes(trigger.triggerUtcMs())) continue;
                double threshold = trigger.thresholdUsd();
                if (threshold == ordinaryThreshold) latestOrdinary.put(trigger.direction(), trigger.triggerUtcMs());
                if (threshold == selectedThreshold && selected.band.equals(trigger.band())) {
                    latestSelected.put(trigger.direction(), trigger.triggerUtcMs());
                }
            }
            boolean ordinary = recent(latestOrdinary.get(entry.direction), entry.entryUtcMs, p.signalMaxAgeMs);
            boolean candidate = recent(latestSelected.get(entry.direction), entry.entryUtcMs, p.signalMaxAgeMs);
            sums.add(entry.netUsd, ordinary, candidate);
            days.computeIfAbsent(entry.entryUtcMs / DAY, unused -> new DayTotals()).add(entry.netUsd, ordinary, candidate);
        }
        var baselineLift = new ArrayList<Double>();
        var ordinaryLift = new ArrayList<Double>();
        int ordinaryDays = 0;
        int candidateDays = 0;
        for (var day : days.values()) {
            if (day.ordinaryN != 0) ordinaryDays++;
            if (day.candidateN != 0) candidateDays++;
            baselineLift.add((day.candidate - day.baseline) / day.n);
            ordinaryLift.add((day.candidate - day.ordinary) / day.n);
        }
        return new Score(days.size(), sums.n, sums.ordinaryN, sums.candidateN, ordinaryDays, candidateDays, mean(sums.baseline, sums.n),
                mean(sums.ordinary, sums.n), mean(sums.candidate, sums.n), lower(baselineLift), lower(ordinaryLift));
    }

    private static boolean recent(Long trigger, long entry, int maxAge) {
        return trigger != null && entry - trigger <= maxAge;
    }

    private static double mean(double sum, int count) {
        return count == 0 ? 0 : sum / count;
    }

    private static Double lower(List<Double> daily) {
        if (daily.size() < 10) return null;
        double mean = daily.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
        double variance = 0;
        double largest = Double.NEGATIVE_INFINITY;
        for (double value : daily) {
            variance += (value - mean) * (value - mean);
            largest = Math.max(largest, value);
        }
        int n = daily.size();
        // Day-clustered heuristic, with both a conservative standard error multiple and a best-day removal check.
        return Math.min(mean - 3 * Math.sqrt(variance / ((double) n * (n - 1))),
                (mean * n - largest) / (n - 1));
    }

    private static int cents(double threshold) {
        if (!(threshold >= .01 && threshold <= 100)) throw new IllegalArgumentException("Invalid USD threshold");
        try {
            return BigDecimal.valueOf(threshold).movePointRight(2).intValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Threshold must use whole cents", invalid);
        }
    }

    private static final class DayTotals {
        int n;
        int ordinaryN;
        int candidateN;
        double baseline;
        double ordinary;
        double candidate;

        void add(double net, boolean useOrdinary, boolean useCandidate) {
            n++;
            baseline += net;
            if (useOrdinary) { ordinary += net; ordinaryN++; }
            if (useCandidate) { candidate += net; candidateN++; }
        }
    }
}
