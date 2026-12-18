package com.quant.alpharsix.server.service;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Produces synthetic parity inputs; never opens broker data, account files, or archive partitions. */
public final class DialogueParityFixture {
    private static final String[] BANDS = {"LOW", "MID", "HIGH"};
    private static final String[] SIDES = {"LONG", "SHORT"};

    public static void main(String[] args) throws Exception {
        if (args.length != 7) {
            throw new IllegalArgumentException("out-dir observation outcome thresholdCents direction band quoteAgeMs");
        }
        Path output = Path.of(args[0]);
        int observation = Integer.parseInt(args[1]);
        int outcome = Integer.parseInt(args[2]);
        int cents = Integer.parseInt(args[3]);
        if (cents < 1 || cents > 10_000) throw new IllegalArgumentException("thresholdCents outside supported range");
        String direction = args[4].toUpperCase(Locale.ROOT);
        String band = args[5].toUpperCase(Locale.ROOT);
        if (!List.of("LOW", "MID", "HIGH", "ALL").contains(band)) throw new IllegalArgumentException("Unknown band");
        int quoteAgeMs = Integer.parseInt(args[6]);
        double usd = cents / 100.0;
        var card = new DialogueTickReplay.Card("XAUUSD.s", observation, outcome, usd, usd, usd,
                direction, "RANGE_15M", quoteAgeMs, 0, 0, 0);
        List<DialogueTickReplay.Tick> ticks = fixture();

        var expected = new StringBuilder("source_index,utcMs,band,direction,thresholdCents\n");
        int count = 0;
        for (var signal : DialogueTickReplay.signals(card, ticks, () -> false)) {
            String actualBand = BANDS[signal.band()];
            if (!band.equals("ALL") && !band.equals(actualBand)) continue;
            count++;
            expected.append(signal.tick()).append(',').append(ticks.get(signal.tick()).utcMs()).append(',')
                    .append(actualBand).append(',').append(SIDES[signal.side()]).append(',').append(cents).append('\n');
        }
        if (count == 0) throw new IllegalArgumentException("This fixture provides no coverage for the selected parameters");
        Files.createDirectory(output); // Refuse a pre-existing directory or partial prior output.
        var fixture = new StringBuilder("utcMs,bid,ask\n");
        for (var tick : ticks) {
            fixture.append(tick.utcMs()).append(',').append(decimal(tick.bid())).append(',')
                    .append(decimal(tick.ask())).append('\n');
        }
        Files.writeString(output.resolve("alpharsix_dialogue_fixture.csv"), fixture);
        Files.writeString(output.resolve("expected_signals.csv"), expected);
        System.out.println("Synthetic fixture rows=" + ticks.size() + ", Java reference triggers=" + count);
    }

    private static List<DialogueTickReplay.Tick> fixture() {
        var original = DialogueTickReplay.syntheticTicks();
        var result = new ArrayList<DialogueTickReplay.Tick>();
        // Leave an explicit gap, force a fresh 15 min warmup, and retain stable ordering for duplicate ms.
        for (int segment = 0; segment < 2; segment++) {
            long offset = segment * 1_207_000L;
            for (int i = 0; i < original.size(); i++) {
                var tick = original.get(i);
                long time = tick.utcMs() + offset;
                result.add(new DialogueTickReplay.Tick(time, tick.bid(), tick.ask()));
                if (i == 9030 || i == 10440) {
                    result.add(new DialogueTickReplay.Tick(time, tick.bid() + 0.06, tick.ask() + 0.06));
                }
            }
        }
        return List.copyOf(result);
    }

    private static String decimal(double value) {
        return BigDecimal.valueOf(value).toPlainString();
    }
}
