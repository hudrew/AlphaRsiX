package com.quant.alpharsix.server.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntToDoubleFunction;

import static com.quant.alpharsix.server.service.DialogueTickReplay.*;
import static org.junit.jupiter.api.Assertions.*;

class DialogueTickReplayTest {
    private static final long BASE = 1_767_600_000_000L;
    private static final Card CARD = new Card("XAUUSD.s", 5, 10, 1, 1, 1, "LONG",
            "RANGE_15M", 1200, 0, .15, .10);

    @Test
    void reportsDeterministicDemoWithoutEvidenceOrInventingUnobservedReturns() {
        var first = replay(CARD, syntheticTicks(), () -> false);
        assertEquals(first, replay(CARD, syntheticTicks(), () -> false));
        assertEquals("INSUFFICIENT_EVIDENCE", first.disposition());
        assertTrue(first.events() > 0);
        assertTrue(first.cells().stream().allMatch(c -> c.direction().equals("LONG")));
        assertTrue(first.cells().stream().filter(c -> c.events() == 0).allMatch(c -> c.netMeanUsd() == null));
    }

    @Test
    void recordsOnlyFirstCrossingAfterAnArmedObservationAndUsesExecutableBidAsk() {
        var ticks = ticks(950, DialogueTickReplayTest::impulse);
        var events = signals(CARD, ticks, () -> false);
        assertEquals(List.of(906, 920), events.stream().map(Signal::tick).toList());
        assertEquals(List.of(2, 2), events.stream().map(Signal::band).toList());
        var result = replay(CARD, ticks, () -> false);
        assertEquals(2, result.events());
        var high = result.cells().stream().filter(c -> c.band().equals("HIGH")).findFirst().orElseThrow();
        assertEquals(2, high.events());
        assertEquals(1, high.hits());
        assertEquals(-1.20, high.netMeanUsd(), 1e-9);
    }

    @Test
    void bothDirectionsShareThePerThresholdEventCooldown() {
        var both = new Card("XAUUSD.s", 5, 10, 1, 1, 1, "BOTH", "RANGE_15M", 1200, 0, 0, 0);
        var quotes = ticks(920, i -> i == 906 ? 2 : i == 907 ? -2 : 0);
        var events = signals(both, quotes, () -> false);
        assertEquals(List.of(906), events.stream().map(Signal::tick).toList());
    }

    @Test
    void changedFuturePricesDoNotChangeThePriorSignalPrefix() {
        var original = ticks(950, DialogueTickReplayTest::impulse);
        var changed = ticks(950, i -> i <= 918 ? impulse(i) : (i % 9) * .8);
        var truncated = List.copyOf(original.subList(0, 919));
        var prefix = signals(CARD, truncated, () -> false);
        assertFalse(prefix.isEmpty());
        assertEquals(prefix, signals(CARD, original, () -> false).stream().filter(s -> s.tick() <= 918).toList());
        assertEquals(prefix, signals(CARD, changed, () -> false).stream().filter(s -> s.tick() <= 918).toList());
    }

    @Test
    void doesNotInventEventsAcrossQuoteGapsOrBeforeTheRangeWarmsUp() {
        var quotes = new ArrayList<>(ticks(950, DialogueTickReplayTest::impulse));
        quotes.subList(913, 928).clear();
        assertEquals(0, replay(CARD, quotes, () -> false).events());
        var early = ticks(920, i -> i >= 898 ? 2 : 0);
        assertTrue(signals(CARD, early, () -> false).isEmpty());
    }

    @Test
    void sameMillisecondUsesInputOrderAndNeverExecutesAtAnEarlierQuote() {
        var quotes = new ArrayList<>(ticks(922, i -> i >= 908 ? 2.5 : 0));
        quotes.add(907, quote(906, 2));
        var events = signals(CARD, quotes, () -> false);
        assertEquals(List.of(907), events.stream().map(Signal::tick).toList());
        var result = replay(CARD, quotes, () -> false);
        var high = result.cells().stream().filter(c -> c.band().equals("HIGH")).findFirst().orElseThrow();
        assertEquals(1, high.events());
        assertEquals(.05, high.netMeanUsd(), 1e-9);
    }

    @Test
    void causalTriggerRemainsUsableWhenFutureOutcomeIsMissing() {
        var prefix = ticks(910, DialogueTickReplayTest::impulse);
        assertEquals(BASE + 906_000, replayTriggers(CARD, prefix, () -> false).getFirst().triggerUtcMs());
        assertTrue(replayEvents(CARD, prefix, () -> false).isEmpty());
        var completed = replayEvents(CARD, ticks(926, DialogueTickReplayTest::impulse), () -> false).getFirst();
        assertEquals(BASE + 916_000, completed.closeUtcMs());
        assertFalse(completed.hit());
    }

    @Test
    void rejectsInvalidInputAndSupportsCancellationDuringTheReplay() {
        var invalidGrid = new Card("XAUUSD.s", 5, 10, .01, .01, .21, "BOTH", "RANGE_15M", 100, 0, 0, 0);
        assertThrows(IllegalArgumentException.class, () -> validate(invalidGrid));
        var invalidCent = new Card("XAUUSD.s", 5, 10, .015, .01, .025, "BOTH", "RANGE_15M", 100, 0, 0, 0);
        assertThrows(IllegalArgumentException.class, () -> validate(invalidCent));
        assertThrows(IllegalArgumentException.class,
                () -> replay(CARD, List.of(new Tick(BASE, 2.0, 1.0)), () -> false));
        assertThrows(IllegalArgumentException.class,
                () -> replay(CARD, List.of(quote(2, 0), quote(1, 0)), () -> false));
        var calls = new AtomicInteger();
        assertThrows(CancellationException.class,
                () -> replay(CARD, syntheticTicks(), () -> calls.incrementAndGet() > 13_000));
    }

    private static double impulse(int i) {
        if (i == 930) return 2.5;
        return (i >= 906 && i <= 907) || (i >= 912 && i <= 913) || (i >= 920 && i <= 929) ? 2 : 0;
    }

    private static List<Tick> ticks(int lastSecond, IntToDoubleFunction path) {
        var result = new ArrayList<Tick>();
        for (int i = 0; i <= lastSecond; i++) result.add(quote(i, path.applyAsDouble(i)));
        return result;
    }

    private static Tick quote(int sec, double move) {
        double mid = 2000 + move + (sec < 880 && sec % 2 == 0 ? .10 : 0);
        return new Tick(BASE + 1_000L * sec, mid - .10, mid + .10);
    }
}
