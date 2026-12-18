package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/** Dedicated offline DEV host only. No Spring bean, web upload, blind mount, or execution route. */
public final class DialogueDevWorkerCli {
    private static final String EVALUATOR = "DIALOGUE_DEV_V1";
    private static final int REPORT_LIMIT = 65_536;
    private static final Set<String> DISPOSITIONS = Set.of("REVIEW_CANDIDATE", "INSUFFICIENT_EVIDENCE", "INCONCLUSIVE");
    private DialogueDevWorkerCli() {}

    record Enrollment(String evidenceSha256, String planSha256, String sourceSha256,
                      String baselineSha256, String costSha256, String evaluatorVersion,
                      DialogueTickReplay.Card card, DialogueEvidenceEvaluator.Window train,
                      DialogueEvidenceEvaluator.Window validation) {}

    public static void main(String[] args) {
        try {
            if (!(args.length == 1 && "run-once".equals(args[0]) || args.length == 2 && "inspect".equals(args[0]))) {
                throw new IOException("Invalid DEV operation");
            }
            Path root = Path.of(required("ROOT")).toAbsolutePath().normalize();
            Path key = Path.of(required("PUBLIC_KEY")).toAbsolutePath().normalize();
            String pin = required("KEY_SHA256");
            try (var ignored = SafePathUtils.openSecureDirectory(root)) {
                if (!Files.getFileStore(root).isReadOnly() || key.startsWith(root))
                    throw new IOException("A dedicated read-only DEV mount and external pinned key are required");
            }
            if ("inspect".equals(args[0])) {
                String hash = requireHash(args[1]);
                Enrollment info = inspect(root.resolve(hash), key, pin);
                if (!hash.equals(info.evidenceSha256())) throw new IOException("Unexpected bundle identity");
                System.out.println(JsonYamlUtils.jsonMapper().writeValueAsString(info));
            } else {
                String url = required("JDBC_URL");
                if (!url.startsWith("jdbc:postgresql:")) throw new IOException("Expected isolated research PostgreSQL");
                var options = new Properties();
                options.setProperty("user", required("DB_USER"));
                options.setProperty("password", System.getenv().getOrDefault("ALPHARSIX_DIALOGUE_DEV_DB_PASSWORD", ""));
                options.setProperty("connectTimeout", "5");
                options.setProperty("socketTimeout", "10");
                String workerKey = required("WORKER_KEY");
                if (workerKey.length() < 32 || workerKey.length() > 256) throw new IOException("Invalid DEV credential");
                String fingerprint = CryptoHashUtils.sha256Hex(workerKey);
                var claim = request(url, options, fingerprint, "claim", Map.of());
                if (claim.has("error")) throw new IOException("DEV claim refused");
                if (!claim.has("id")) {
                    System.out.println("DEV_QUEUE_EMPTY");
                    return;
                }
                var id = UUID.fromString(claim.path("id").asText());
                int attempt = claim.path("attempt").asInt();
                if (attempt < 1 || attempt > 3) throw new IOException("Invalid DEV lease");
                String hash = requireHash(claim.path("evidenceSha256").asText());
                Path input = root.resolve(hash);
                Map<String, Object> report;
                try {
                    if (!Files.isDirectory(input, LinkOption.NOFOLLOW_LINKS)) {
                        fail(url, options, fingerprint, id, attempt, "INPUT_NOT_MOUNTED");
                        return;
                    }
                    // Never trust a raw path, mutable candidate, or partition from a request.
                    Enrollment registered = inspect(input, key, pin);
                    verifyClaim(claim, registered);
                    report = evaluate(input, key, pin, registered);
                } catch (IOException | java.security.GeneralSecurityException | IllegalArgumentException ex) {
                    fail(url, options, fingerprint, id, attempt, "INPUT_INVALID");
                    return;
                } catch (Exception ex) {
                    fail(url, options, fingerprint, id, attempt, "EXECUTION_FAILED");
                    return;
                }
                var accepted = request(url, options, fingerprint, "complete", Map.of("id", id, "attempt", attempt, "report", report));
                if (accepted.has("error")) {
                    // A stale lease or revocation never falls back to writing an artifact outside the fenced DB transition.
                    if (accepted.path("error").asInt() == 400)
                        fail(url, options, fingerprint, id, attempt, "REPORT_INVALID");
                    else System.out.println("DEV_RESULT_NOT_ACCEPTED");
                    return;
                }
                System.out.println("DEV_RESULT_ACCEPTED");
            }
        } catch (Exception ex) {
            // Exception text may include database URLs, mounts, private configuration or input data.
            System.err.println("DIALOGUE_DEV_OPERATION_REFUSED");
            System.exit(2);
        }
    }

    static Enrollment inspect(Path bundle, Path key, String pin) throws IOException, java.security.GeneralSecurityException {
        try (var files = DialogueReviewFiles.open(bundle, key, pin, "DEV")) {
            byte[] raw = files.verified("plan.json", REPORT_LIMIT);
            var study = DialogueReviewFiles.JSON.forType(DialogueReviewCli.Study.class)
                    .<DialogueReviewCli.Study>readValue(raw);
            if (study == null || study.plan() == null || !study.plan().costsVerified()) throw new IOException("DEV costs not approved");
            DialogueTickReplay.validate(study.card());
            if (!"BOTH".equals(study.card().direction())) throw new IOException("DEV card must cover both directions");
            var plan = study.plan();
            long start = Math.round(study.card().thresholdMinUsd()*100), end = Math.round(study.card().thresholdMaxUsd()*100);
            long step = Math.round(study.card().thresholdStepUsd()*100);
            if (java.util.stream.Stream.concat(plan.candidates().stream().map(DialogueEvidenceEvaluator.Candidate::thresholdUsd),
                    java.util.stream.Stream.of(plan.ordinaryThresholdUsd())).anyMatch(v -> {
                        long cents = Math.round(v*100);
                        return cents < start || cents > end || (cents-start)%step != 0;
                    })) throw new IOException("DEV thresholds do not match the sealed grid");
            JsonNode meta = files.metadata(), slices = meta.path("quoteSlices"), inventory = meta.path("files");
            if (!slices.isArray() || slices.isEmpty() || slices.size() > 256) throw new IOException("Invalid DEV inventory");
            Set<String> names = new HashSet<>(Set.of("plan.json","expected.json","opportunities.json"));
            boolean trains = false, validates = false;
            long previous = 0;
            for (JsonNode item : slices) {
                String file = item.path("file").asText();
                JsonNode fromValue = item.path("fromUtcMs"), toValue = item.path("toUtcMs");
                long from = fromValue.asLong(), to = toValue.asLong();
                if (!file.matches("ticks-[0-9]{3}\\.csv") || !names.add(file) || !fromValue.isIntegralNumber()
                        || !toValue.isIntegralNumber() || !fromValue.canConvertToLong() || !toValue.canConvertToLong()
                        || from < previous || from <= 0 || to <= from || to-from <= 900_000)
                    throw new IOException("Invalid DEV quote slice");
                if (contains(plan.train(), from, to)) trains = true;
                else if (contains(plan.validation(), from, to)) validates = true;
                else throw new IOException("Only TRAIN and VALID slices are permitted");
                previous = to;
            }
            if (!trains || !validates || inventory.size() != names.size()) throw new IOException("Incomplete DEV inventory");
            for (String name : names) requireHash(inventory.path(name).asText());
            return new Enrollment(files.digest(), CryptoHashUtils.sha256Hex(raw),
                    requireHash(meta.path("sourceProofSha256").asText()), requireHash(meta.path("baselineSha256").asText()),
                    requireHash(meta.path("costProfileSha256").asText()), EVALUATOR, study.card(), plan.train(), plan.validation());
        }
    }

    static void verifyClaim(JsonNode claim, Enrollment input) throws IOException {
        var json = JsonYamlUtils.jsonMapper();
        if (input == null || !input.evidenceSha256().equals(claim.path("evidenceSha256").asText())
                || !input.planSha256().equals(claim.path("planSha256").asText())
                || !input.sourceSha256().equals(claim.path("sourceSha256").asText())
                || !input.baselineSha256().equals(claim.path("baselineSha256").asText())
                || !input.costSha256().equals(claim.path("costSha256").asText())
                || !EVALUATOR.equals(claim.path("evaluatorVersion").asText())
                || !input.card().equals(json.treeToValue(claim.path("card"), DialogueTickReplay.Card.class))
                || !input.train().equals(json.treeToValue(claim.path("train"), DialogueEvidenceEvaluator.Window.class))
                || !input.validation().equals(json.treeToValue(claim.path("validation"), DialogueEvidenceEvaluator.Window.class)))
            throw new IOException("Frozen input details do not match the DEV lease");
    }

    static Map<String, Object> evaluate(Path bundle, Path key, String pin, Enrollment input) throws Exception {
        Path temporary = Files.createTempDirectory("alpha-dialogue-dev-");
        Path output = temporary.resolve("report.json");
        try {
            DialogueReviewCli.main(new String[]{"DEV", bundle.toString(), key.toString(), pin, output.toString()});
            if (Files.size(output) > REPORT_LIMIT) throw new IOException("DEV report exceeds the result budget");
            return summarize(Files.readAllBytes(output), input);
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(temporary);
        }
    }

    static Map<String, Object> summarize(byte[] bytes, Enrollment input) throws IOException {
        if (bytes.length == 0 || bytes.length > REPORT_LIMIT) throw new IOException("Invalid report size");
        JsonNode report = DialogueReviewFiles.JSON.readTree(bytes);
        if (!"ALPHARSIX_DIALOGUE_EVIDENCE_V1".equals(report.path("schema").asText())
                || !"DEV".equals(report.path("stage").asText()) || !"HUMAN_REVIEW_ONLY".equals(report.path("disposition").asText())
                || !input.evidenceSha256().equals(report.path("reviewManifestSha256").asText())
                || !input.planSha256().equals(report.path("planSha256").asText())
                || !input.sourceSha256().equals(report.path("sourceProofSha256").asText())
                || !input.costSha256().equals(report.path("costProfileSha256").asText())
                || !input.baselineSha256().equals(report.path("baselineSha256").asText())
                || report.has("frozen") || report.has("devResultSha256"))
            throw new IOException("DEV report does not match the frozen signed identity");
        JsonNode evidence = report.path("evidence");
        String verdict = evidence.path("disposition").asText();
        if (!DISPOSITIONS.contains(verdict)) throw new IOException("Unsupported evidence disposition");
        var summary = new LinkedHashMap<String, Object>();
        summary.put("stage", "DEV");
        summary.put("verdict", verdict);
        summary.put("evaluatorVersion", EVALUATOR);
        summary.put("reportSha256", CryptoHashUtils.sha256Hex(bytes));
        summary.put("evidenceSha256", input.evidenceSha256());
        summary.put("planSha256", input.planSha256());
        summary.put("sourceSha256", input.sourceSha256());
        summary.put("baselineSha256", input.baselineSha256());
        summary.put("costSha256", input.costSha256());
        JsonNode candidate = evidence.path("candidate");
        if (!candidate.isMissingNode() && !candidate.isNull()) {
            String band = candidate.path("band").asText();
            JsonNode threshold = candidate.path("thresholdUsd");
            if (!Set.of("LOW","MID","HIGH").contains(band) || !threshold.isNumber())
                throw new IOException("Invalid DEV candidate");
            summary.put("candidate", Map.of("band", band, "thresholdUsd", threshold.decimalValue()));
        }
        score(evidence.path("training"), "training", summary);
        score(evidence.path("validation"), "validation", summary);
        return Map.copyOf(summary);
    }

    private static void score(JsonNode node, String key, Map<String, Object> summary) throws IOException {
        if (node.isMissingNode() || node.isNull()) return;
        var score = new LinkedHashMap<String, Object>();
        for (String count : Set.of("utcDays","opportunities","ordinaryAccepted","candidateAccepted","ordinaryAcceptedDays","candidateAcceptedDays")) {
            JsonNode value = node.path(count);
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue()<0 || value.intValue()>100_000)
                throw new IOException("Invalid DEV result count");
            score.put(count, value.intValue());
        }
        for (String metric : Set.of("baselineMeanUsd","ordinaryMeanUsd","candidateMeanUsd","lowerVsBaselineUsd","lowerVsOrdinaryUsd")) {
            JsonNode value = node.path(metric);
            if (metric.startsWith("lower") && (value.isMissingNode() || value.isNull())) continue;
            if (!value.isNumber() || value.decimalValue().abs().compareTo(BigDecimal.valueOf(100_000_000))>0)
                throw new IOException("Invalid DEV result metric");
            score.put(metric,value.decimalValue());
        }
        summary.put(key,score);
    }

    private static boolean contains(DialogueEvidenceEvaluator.Window window, long from, long to) {
        return from >= window.fromUtcMs() && to <= window.toUtcMs();
    }

    private static String requireHash(String value) throws IOException {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new IOException("Invalid SHA-256 identity");
        return value;
    }

    private static String required(String suffix) throws IOException {
        String value = System.getenv("ALPHARSIX_DIALOGUE_DEV_" + suffix);
        if (value == null || value.isBlank()) throw new IOException("Missing DEV configuration");
        return value;
    }

    private static JsonNode request(String url, Properties options, String fingerprint, String operation, Map<String, ?> data)
            throws Exception {
        var json = JsonYamlUtils.jsonMapper();
        try (var db = DriverManager.getConnection(url, options);
             var stmt = db.prepareStatement("select ah.dialogue_dev_request(?,?,cast(? as jsonb))::text")) {
            stmt.setString(1, fingerprint);
            stmt.setString(2, operation);
            stmt.setString(3, json.writeValueAsString(data));
            try (var rs = stmt.executeQuery()) {
                if (!rs.next()) throw new IOException("No DEV response");
                return json.readTree(rs.getString(1));
            }
        }
    }

    private static void fail(String url, Properties options, String fingerprint, UUID id, int attempt, String reason) throws Exception {
        request(url, options, fingerprint, "fail", Map.of("id", id, "attempt", attempt, "reason", reason));
        System.out.println("DEV_RUN_NOT_COMPLETED");
    }
}
