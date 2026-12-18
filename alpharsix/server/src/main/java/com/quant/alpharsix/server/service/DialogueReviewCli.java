package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.quant.alpharsix.server.service.DialogueEvidenceEvaluator.*;

public final class DialogueReviewCli {
    private static final int CONFIG_LIMIT = 64 * 1024;
    private static final int ROW_LIMIT = 100_000;
    private static final int MAX_SLICES = 256;

    record Study(DialogueTickReplay.Card card, Plan plan) {}
    record Frozen(String devResultSha256, String planSha256, String costProfileSha256,
                  String baselineSha256, Candidate candidate) {}
    record QuoteSlice(String file, long from, long to) {}

    private DialogueReviewCli() {}

    /**
     * Run on an independent offline review machine. No shared or dashboard application mount.
     * DEV: bundle trusted.der trustedKeySha result.json
     * HOLDOUT: bundle trusted.der trustedKeySha result.json durable-review-journal-directory
     */
    public static void main(String[] args) throws Exception {
        if (!(args.length == 5 && "DEV".equals(args[0]) || args.length == 6 && "HOLDOUT".equals(args[0]))) {
            throw new IllegalArgumentException("Expected stage bundle public-key key-sha output [holdout-journal]");
        }
        Path root = Path.of(args[1]);
        Path output = Path.of(args[4]).toAbsolutePath().normalize();
        if (output.startsWith(root.toAbsolutePath().normalize()) || Files.exists(output, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a new output path outside the signed input");
        }
        try (var signed = DialogueReviewFiles.open(root, Path.of(args[2]), args[3], args[0])) {
            var input = signed.verified("plan.json", CONFIG_LIMIT);
            var fingerprint = CryptoHashUtils.sha256Hex(input);
            Study study = DialogueReviewFiles.JSON.forType(Study.class).readValue(input);
            validateStudy(study);
            boolean blind = args[0].equals("HOLDOUT");
            Frozen frozen = blind ? frozen(signed, fingerprint) : null;
            if (blind) consumeHoldout(Path.of(args[5]), signed.metadata().path("sourceProofSha256").asText(), fingerprint);
            List<ExpectedEntry> expected = List.of(DialogueReviewFiles.JSON.forType(ExpectedEntry[].class)
                    .<ExpectedEntry[]>readValue(signed.verified("expected.json", 12 * 1024 * 1024)));
            List<Opportunity> opportunities = List.of(DialogueReviewFiles.JSON.forType(Opportunity[].class)
                    .<Opportunity[]>readValue(signed.verified("opportunities.json", 12 * 1024 * 1024)));
            var triggers = replay(signed, study, blind, expected);
            var meta = signed.metadata();
            var report = new java.util.LinkedHashMap<String, Object>(Map.of(
                    "schema", "ALPHARSIX_DIALOGUE_EVIDENCE_V1", "stage", args[0],
                    "reviewManifestSha256", signed.digest(), "planSha256", fingerprint,
                    "sourceProofSha256", meta.path("sourceProofSha256").asText(),
                    "baselineSha256", meta.path("baselineSha256").asText(),
                    "costProfileSha256", meta.path("costProfileSha256").asText(),
                    "disposition", "HUMAN_REVIEW_ONLY"));
            if (blind) {
                var score = DialogueEvidenceEvaluator.compareFrozenHoldout(study.plan(), frozen.candidate(),
                        triggers, expected, opportunities);
                report.put("evidence", score);
                report.put("reviewDisposition", DialogueEvidenceEvaluator.disposition(study.plan(), score));
                report.put("devResultSha256", frozen.devResultSha256());
                report.put("frozen", Map.of("observationSeconds", study.card().observationSeconds(),
                        "outcomeSeconds", study.card().outcomeSeconds(), "quoteAgeMs", study.card().quoteAgeMs(),
                        "thresholdCents", Math.round(100 * frozen.candidate().thresholdUsd()), "band", frozen.candidate().band()));
            } else {
                var selection = DialogueEvidenceEvaluator.select(study.plan(), triggers, expected, opportunities);
                var detail = new java.util.LinkedHashMap<String, Object>();
                detail.put("disposition", selection.disposition());
                detail.put("candidate", selection.candidate());
                detail.put("training", selection.training());
                detail.put("validation", selection.validation());
                report.put("evidence", detail);
            }
            writeOnce(output, report);
        }
    }

    private static void validateStudy(Study study) throws IOException {
        if (study == null || study.plan() == null || !study.plan().costsVerified()) throw new IOException("Incomplete approved study plan");
        DialogueTickReplay.validate(study.card());
        if (!"BOTH".equals(study.card().direction())) throw new IOException("A formal cohort requires a bidirectional card");
        long first = Math.round(study.card().thresholdMinUsd() * 100);
        long last = Math.round(study.card().thresholdMaxUsd() * 100);
        long step = Math.round(study.card().thresholdStepUsd() * 100);
        var candidates = java.util.stream.Stream.concat(study.plan().candidates().stream().map(Candidate::thresholdUsd),
                java.util.stream.Stream.of(study.plan().ordinaryThresholdUsd()));
        if (candidates.anyMatch(value -> {
            long cents = Math.round(value * 100);
            return cents < first || cents > last || (cents - first) % step != 0;
        })) throw new IOException("Approved thresholds do not match the replay grid");
    }

    private static Frozen frozen(DialogueReviewFiles files, String planSha) throws IOException {
        Frozen frozen = DialogueReviewFiles.JSON.forType(Frozen.class)
                .readValue(files.verified("frozen.json", CONFIG_LIMIT));
        if (frozen == null || frozen.candidate() == null || !planSha.equals(frozen.planSha256())
                || frozen.devResultSha256() == null || !frozen.devResultSha256().matches("[0-9a-f]{64}")
                || !files.metadata().path("costProfileSha256").asText().equals(frozen.costProfileSha256())
                || !files.metadata().path("baselineSha256").asText().equals(frozen.baselineSha256())) {
            throw new IOException("Blind review is not bound to a frozen DEV result and plan");
        }
        return frozen;
    }

    private static void consumeHoldout(Path journal, String sourceDigest, String fingerprint) throws IOException {
        if (!Files.isDirectory(journal, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The independent reviewer must provision a durable journal directory");
        }
        try (var directory = com.quant.alpharsix.server.framework.util.SafePathUtils.openSecureDirectory(journal);
             var receipt = directory.newByteChannel(Path.of(sourceDigest + ".used"), java.util.Set.of(
                     java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.CREATE_NEW,
                     java.nio.file.StandardOpenOption.SYNC, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
            var bytes = java.nio.ByteBuffer.wrap(fingerprint.getBytes(StandardCharsets.US_ASCII));
            while (bytes.hasRemaining()) receipt.write(bytes);
        }
    }

    private static List<DialogueTickReplay.Trigger> replay(DialogueReviewFiles signed, Study study,
                                                           boolean blind, List<ExpectedEntry> expected) throws IOException {
        var slices = slices(signed.metadata(), study.plan(), blind);
        if (expected.size() > ROW_LIMIT) throw new IOException("EA cohort exceeds the review budget");
        var out = new ArrayList<DialogueTickReplay.Trigger>();
        int assigned = 0;
        for (var slice : slices) {
            var ticks = parseQuotes(signed.verified(slice.file(), 8 * 1024 * 1024), slice);
            assigned += localCoverage(ticks, expected, slice, study);
            out.addAll(DialogueTickReplay.replayTriggers(study.card(), ticks, () -> false));
            if (out.size() > 1_000_000) throw new IOException("Trigger count exceeds evidence budget");
        }
        if (assigned != expected.size()) throw new IOException("An EA entry is outside the signed quote slices");
        return List.copyOf(out);
    }

    private static int localCoverage(List<DialogueTickReplay.Tick> ticks, List<ExpectedEntry> expected,
                                     QuoteSlice slice, Study study) throws IOException {
        long[] continuityStart = new long[ticks.size()];
        long previous = ticks.getFirst().utcMs();
        int quoteAge = study.card().quoteAgeMs();
        for (int i = 0; i < ticks.size(); i++) {
            long t = ticks.get(i).utcMs();
            if (t < previous) throw new IOException("Reviewed quote order is invalid");
            continuityStart[i] = i == 0 || t - previous > quoteAge ? t : continuityStart[i - 1];
            previous = t;
        }
        int assigned = 0;
        long prehistory = 900_000L + study.plan().signalMaxAgeMs();
        for (var entry : expected) {
            long t = entry.entryUtcMs();
            if (t < slice.from() || t >= slice.to()) continue;
            int l = 0, r = ticks.size();
            while (l < r) {
                int m = l + (r - l) / 2;
                if (ticks.get(m).utcMs() < t) l = m + 1;
                else r = m;
            }
            if (l == 0 || t - ticks.get(l - 1).utcMs() > quoteAge || t - continuityStart[l - 1] <= prehistory) {
                throw new IOException("EA entry lacks continuous, causal signed quotes");
            }
            assigned++;
        }
        return assigned;
    }

    private static List<QuoteSlice> slices(JsonNode meta, Plan plan, boolean blind) throws IOException {
        JsonNode items = meta.path("quoteSlices");
        if (!items.isArray() || items.isEmpty() || items.size() > MAX_SLICES) throw new IOException("Invalid reviewed quote slices");
        var result = new ArrayList<QuoteSlice>();
        var names = new java.util.HashSet<String>();
        long previous = 0;
        for (JsonNode row : items) {
            String name = row.path("file").asText();
            long from = row.path("fromUtcMs").asLong(-1);
            long to = row.path("toUtcMs").asLong(-1);
            boolean inSplit = blind ? within(from, to, plan.holdout())
                    : within(from, to, plan.train()) || within(from, to, plan.validation());
            if (!name.matches("ticks-[0-9]{3}\\.csv") || !names.add(name) || !inSplit || from < previous
                    || from <= 0 || to <= from || to - from <= 900_000) throw new IOException("Quote slice crosses study boundary or lacks warmup");
            previous = to;
            result.add(new QuoteSlice(name, from, to));
        }
        return List.copyOf(result);
    }

    private static boolean within(long from, long to, Window window) {
        return window != null && from >= window.fromUtcMs() && to <= window.toUtcMs();
    }

    private static List<DialogueTickReplay.Tick> parseQuotes(byte[] raw, QuoteSlice slice) throws IOException {
        var ticks = new ArrayList<DialogueTickReplay.Tick>();
        try (var reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(raw), StandardCharsets.US_ASCII))) {
            if (!"utcMs,bid,ask".equals(reader.readLine())) throw new IOException("Expected bounded UTC bid/ask CSV");
            for (String line; (line = reader.readLine()) != null;) {
                if (line.length() > 96 || ticks.size() == ROW_LIMIT) throw new IOException("Quote slice exceeds the replay budget");
                String[] fields = line.split(",", -1);
                if (fields.length != 3) throw new IOException("Unexpected quote columns");
                long time = Long.parseLong(fields[0]);
                if (time < slice.from() || time >= slice.to()) throw new IOException("Quote falls outside the signed UTC window");
                ticks.add(new DialogueTickReplay.Tick(time, Double.parseDouble(fields[1]), Double.parseDouble(fields[2])));
            }
        }
        if (ticks.isEmpty()) throw new IOException("No double-sided quotes in signed slice");
        return ticks;
    }

    private static void writeOnce(Path output, Object report) throws IOException {
        Path stage = Files.createTempFile(output.getParent(), ".alpha-evidence-", ".tmp");
        try {
            JsonYamlUtils.jsonMapper().writeValue(stage.toFile(), report);
            Files.createLink(output, stage); // Same-filesystem, atomic, refuses overwrite.
        } finally {
            Files.deleteIfExists(stage);
        }
    }
}
