package com.quant.alpharsix.server.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.quant.alpharsix.server.service.DialogueEvidenceEvaluator.*;
import static org.junit.jupiter.api.Assertions.*;

class DialogueEvidenceEvaluatorTest {
    private static final long DAY = 86_400_000;
    private static final long START = Instant.parse("2026-01-05T00:00:00Z").toEpochMilli();
    private static final Candidate HIGH = new Candidate("HIGH", 2);
    private static final Candidate LOW = new Candidate("LOW", 2);

    private record Data(List<DialogueTickReplay.Trigger> triggers, List<ExpectedEntry> expected, List<Opportunity> net) {}

    @Test
    void freezesOneTrainCandidateAndScoresBothComparatorsOnExactSameCohort() {
        var p = plan(true);
        var d = development(false);
        var s = select(p, d.triggers, d.expected, d.net);
        assertEquals("REVIEW_CANDIDATE", s.disposition());
        assertEquals(HIGH, s.candidate());
        assertEquals(48, s.validation().opportunities());
        assertEquals(24, s.validation().ordinaryAccepted());
        assertEquals(24, s.validation().candidateAccepted());
        assertEquals(12, s.validation().candidateAcceptedDays());
        assertEquals(-.25, s.validation().baselineMeanUsd());
        assertEquals(0, s.validation().ordinaryMeanUsd());
        assertEquals(1, s.validation().candidateMeanUsd());
        assertEquals(1, s.validation().lowerVsOrdinaryUsd());
        assertEquals(1.25, s.validation().lowerVsBaselineUsd());
    }

    @Test
    void reversingValidationDoesNotChangeTheFrozenCandidate() {
        var d = development(true);
        var s = select(plan(true), d.triggers, d.expected, d.net);
        assertEquals(HIGH, s.candidate());
        assertEquals("INCONCLUSIVE", s.disposition());
        assertTrue(s.validation().candidateMeanUsd() < 0);
    }

    @Test
    void holdoutCannotChangeCandidatesOrBeIncludedInDevelopment() {
        var plan = plan(true);
        var d = development(false);
        var selection = select(plan, d.triggers, d.expected, d.net);
        var blind = data(24, 12, true, false);
        Score result = compareHoldout(plan, selection, blind.triggers, blind.expected, blind.net);
        assertEquals("INCONCLUSIVE", disposition(plan, result));
        assertEquals(result, compareFrozenHoldout(plan, HIGH, blind.triggers, blind.expected, blind.net));
        assertThrows(IllegalArgumentException.class, () -> compareFrozenHoldout(plan, new Candidate("MID", 2),
                blind.triggers, blind.expected, blind.net));
        assertEquals(HIGH, selection.candidate());
        assertThrows(IllegalArgumentException.class, () -> select(plan, blind.triggers, blind.expected, blind.net));
        assertThrows(IllegalArgumentException.class,
                () -> compareHoldout(plan, selection, d.triggers, d.expected, d.net));
    }

    @Test
    void missingCostsSampleConcentrationAndSameTimestampEventsDoNotQualify() {
        var d = development(false);
        assertEquals("COSTS_UNVERIFIED", select(plan(false), d.triggers, d.expected, d.net).disposition());
        var few = data(0, 4, false, false);
        assertEquals("INSUFFICIENT_EVIDENCE", select(plan(true), few.triggers, few.expected, few.net).disposition());
        var concentrated = data(0, 24, false, true);
        assertEquals("INSUFFICIENT_EVIDENCE", select(plan(true), concentrated.triggers,
                concentrated.expected, concentrated.net).disposition());
        // 500 ms offset becomes exactly equal to the entry, which lacks a comparable EA sequence.
        var revised = d.triggers.stream().map(t -> new DialogueTickReplay.Trigger(t.triggerUtcMs() + 500,
                t.band(), t.thresholdUsd(), t.direction())).toList();
        assertEquals("INSUFFICIENT_EVIDENCE", select(plan(true), revised, d.expected, d.net).disposition());
    }

    @Test
    void rejectsDroppedMismatchedOverlappingAndNonfiniteOutcomes() {
        var d = development(false);
        assertThrows(IllegalArgumentException.class, () -> select(plan(true), d.triggers, d.expected,
                d.net.subList(1, d.net.size())));
        var altered = new ArrayList<>(d.net);
        var o = altered.getFirst();
        altered.set(0, new Opportunity("alien", o.entryUtcMs(), o.closeUtcMs(), o.direction(), o.netUsd()));
        assertThrows(IllegalArgumentException.class, () -> select(plan(true), d.triggers, d.expected, altered));
        altered.set(0, new Opportunity(o.id(), o.entryUtcMs(), altered.get(1).entryUtcMs() + 1, o.direction(), o.netUsd()));
        assertThrows(IllegalArgumentException.class, () -> select(plan(true), d.triggers, d.expected, altered));
        altered.set(0, new Opportunity(o.id(), o.entryUtcMs(), o.closeUtcMs(), o.direction(), Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> select(plan(true), d.triggers, d.expected, altered));
    }

    private static Plan plan(boolean costsVerified) {
        return new Plan(window(0), window(12), window(24), List.of(HIGH, LOW), 1.5, 1_000, 10, 30, 10, costsVerified);
    }

    private static Window window(int startDay) {
        return new Window(START + startDay * DAY, START + (startDay + 12) * DAY);
    }

    private static Data development(boolean reverseValid) {
        var train = data(0, 12, false, false);
        var valid = data(12, 12, reverseValid, false);
        return new Data(append(train.triggers, valid.triggers), append(train.expected, valid.expected),
                append(train.net, valid.net));
    }

    private static <T> List<T> append(List<T> first, List<T> second) {
        var values = new ArrayList<>(first);
        values.addAll(second);
        return values;
    }

    private static Data data(int start, int count, boolean reversed, boolean concentrated) {
        var triggers = new ArrayList<DialogueTickReplay.Trigger>();
        var expected = new ArrayList<ExpectedEntry>();
        var net = new ArrayList<Opportunity>();
        double[] values = {3, -3, -2, 1};
        for (int day = start; day < start + count; day++) {
            for (int slot = 0; slot < 4; slot++) {
                long time = START + day * DAY + (slot + 1) * 100_000L;
                String id = day + "-" + slot;
                expected.add(new ExpectedEntry(id, time, "LONG"));
                net.add(new Opportunity(id, time, time + 2_000, "LONG", values[slot] * (reversed ? -1 : 1)));
                if (concentrated && day % 12 >= 4) continue;
                if (slot < 2) triggers.add(new DialogueTickReplay.Trigger(time - 500, "LOW", 1.5, "LONG"));
                if (slot != 2) triggers.add(new DialogueTickReplay.Trigger(time - 500,
                        slot == 1 ? "LOW" : "HIGH", 2, "LONG"));
            }
        }
        return new Data(triggers, expected, net);
    }
}
