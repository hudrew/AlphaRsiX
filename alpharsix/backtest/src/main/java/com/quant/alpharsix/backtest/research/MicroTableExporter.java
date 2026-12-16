package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.loader.*;
import com.quant.alpharsix.common.model.*;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.io.*;
import java.lang.foreign.Arena;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static com.quant.alpharsix.backtest.research.AlphaReplay.*;
import static java.math.BigDecimal.*;

/**
 * One-pass short-term & ultra-short-term Java wide-table + real-Tick label exporter (docs/v3.0/11).
 *
 * <p>Exports:
 * <ul>
 *   <li>{@code micro_features.jsonl}: dual-clock (M1 close + microstructure event) causal wide table</li>
 *   <li>{@code micro_labels.jsonl}: real-Tick pre-materialized labels across path E-Ratio horizons
 *       ({@code S30..M60}), asymmetric trailing/breakeven exits ({@code SCALP_ASYM}, {@code INTRADAY_TRAIL},
 *       {@code MEANREV_QUICK}), and penetration-verified limit pullbacks ({@code LIMIT_PULLBACK_15S/60S})</li>
 *   <li>{@code micro_manifest.json}: provenance, plan, trading days, horizons, counts, and SHA-256 digests</li>
 * </ul>
 * Never reads HOLDOUT/BLIND partitions and never alters legacy {@code AlphaReplay} or {@code BaseTableExporter}.
 */
public final class MicroTableExporter {

    record LabelTemplate(
            String code,
            String method,       // PATH | ASYM_MARKET | LIMIT_PULLBACK
            long durationMs,
            double slAtr,
            double tpAtr,
            double beTriggerAtr,
            double trailDistAtr,
            long limitWaitMs,
            double limitPullbackAtr
    ) {}

    static final List<LabelTemplate> STANDARD_TEMPLATES = List.of(
            // Pure path horizons for E-Ratio = Mean(MFE/ATR) / Mean(MAE/ATR)
            path("S30", 30_000L),
            path("S60", 60_000L),
            path("S180", 180_000L),
            path("S300", 300_000L),
            path("M15", 900_000L),
            path("M30", 1_800_000L),
            path("M60", 3_600_000L),
            // Asymmetric market exit templates
            new LabelTemplate("SCALP_ASYM", "ASYM_MARKET", 300_000L, 0.8, Double.NaN, 0.7, 0.6, 0L, 0.0),
            new LabelTemplate("INTRADAY_TRAIL", "ASYM_MARKET", 1_800_000L, 1.0, Double.NaN, 0.8, 0.7, 0L, 0.0),
            new LabelTemplate("MEANREV_QUICK", "ASYM_MARKET", 600_000L, 1.0, 1.2, Double.NaN, Double.NaN, 0L, 0.0),
            // Penetration-verified limit pullback templates (anti-beautification: must penetrate >= eps)
            new LabelTemplate("LIMIT_PULLBACK_15S", "LIMIT_PULLBACK", 300_000L, 0.8, Double.NaN, 0.7, 0.6, 15_000L, 0.20),
            new LabelTemplate("LIMIT_PULLBACK_60S", "LIMIT_PULLBACK", 600_000L, 1.0, 1.2, Double.NaN, Double.NaN, 60_000L, 0.25)
    );

    private static LabelTemplate path(String code, long durationMs) {
        return new LabelTemplate(code, "PATH", durationMs, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0L, 0.0);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SessionSlippage(Double normal_pips, Double stress_pips, Integer samples, String source) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SlippageCalibration(Map<String, SessionSlippage> sessions, Double pip_size,
                               Long first_observed_ms, Long last_observed_ms, Integer slippage_samples,
                               String venue, String broker_symbol) {
        double normalPips(String session, double fallback) {
            var s = sessions.get(session);
            return s == null || "CONFIG_DEFAULT".equals(s.source()) ? fallback : s.normal_pips();
        }
        double stressPips(String session, double fallback) {
            var s = sessions.get(session);
            return s == null || "CONFIG_DEFAULT".equals(s.source()) ? fallback : s.stress_pips();
        }
    }

    record MicroLabel(
            String row_id,
            String instrument_id,
            String horizon,
            String method,
            int direction,
            String cost_version,
            String account_ccy,
            boolean filled,
            Long entry_ms,
            Long exit_ms,
            Long label_available_ms,
            Double entry_px,
            Double exit_px,
            Double mid_return,
            Double forward_return,
            Double mfe_atr,
            Double mae_atr,
            Long time_to_mfe_ms,
            Long time_to_mae_ms,
            String exit_reason,
            Integer rollover_days,
            Double zero_bps,
            Double normal_bps,
            Double stress_bps,
            String status,
            String reason_code,
            Long exit_trigger_ms
    ) {}

    public static void main(String[] args) throws Exception {
        run(args, System.getenv(TrainingTickAdmission.KEY_SETTING), System.getenv(BrokerCostAdmission.PIN_SETTING));
    }

    static void run(String[] args, String registrarKey) throws Exception {
        run(args, registrarKey, null);
    }

    static void run(String[] args, String registrarKey, String pinnedCostSha) throws Exception {
        String planArg = null;
        Path slipCalPath = null;
        boolean requirePinned = pinnedCostSha != null;
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--plan".equals(arg)) {
                if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for --plan");
                planArg = args[++i];
            } else if (arg.startsWith("--plan=")) {
                planArg = arg.substring("--plan=".length());
            } else if ("--require-pinned-costs".equals(arg)) {
                requirePinned = true;
            } else if ("--slippage-calibration".equals(arg)) {
                if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for --slippage-calibration");
                slipCalPath = Path.of(args[++i]);
            } else if (arg.startsWith("--slippage-calibration=")) {
                slipCalPath = Path.of(arg.substring("--slippage-calibration=".length()));
            } else {
                positional.add(arg);
            }
        }
        if (positional.size() < 2 || positional.size() > 3) {
            throw new IllegalArgumentException(
                    "MicroTableExporter [--plan FILE] [--slippage-calibration FILE] [--require-pinned-costs]"
                            + " CONFIG NEW_OUTPUT [TRAIN_DIRECTORY]");
        }
        var config = Path.of(positional.get(0));
        var out = Path.of(positional.get(1));
        var train = positional.size() == 3 ? Path.of(positional.get(2)) : null;
        if (requirePinned && (pinnedCostSha == null || pinnedCostSha.isBlank() || slipCalPath == null || train == null)) {
            throw new IllegalArgumentException("Pinned costs require TRAIN, --slippage-calibration and "
                    + BrokerCostAdmission.PIN_SETTING);
        }
        export(config, out, train, planArg, slipCalPath, registrarKey, pinnedCostSha);
    }

    private static void export(Path config, Path out, Path train, String planArg,
                               Path slipCalPath, String registrarKey, String pinnedCostSha) throws Exception {
        Path planPath = resolvePlanPath(config, planArg);
        String planKey = planPath.getFileName().toString();
        Path instrumentsPath = config.resolve("instruments.yaml");
        byte[] pinnedPlan = pinnedCostSha == null ? null : BrokerCostAdmission.snapshot(planPath);
        byte[] pinnedSpecs = pinnedCostSha == null ? null : BrokerCostAdmission.snapshot(instrumentsPath);
        var plan = pinnedPlan == null ? JsonYamlMappers.yaml().readValue(planPath.toFile(), Plan.class)
                : JsonYamlMappers.yaml().readValue(pinnedPlan, Plan.class);
        var calendarRule = MarketRuleRegistry.requireCalendar(plan.calendar());
        var registry = pinnedSpecs == null ? InstrumentRegistry.loadYaml(instrumentsPath)
                : InstrumentRegistry.loadYaml(pinnedSpecs);
        if (pinnedCostSha != null && (!List.of("XAUUSD").equals(plan.symbols()) || !"USD".equals(plan.accountCurrency()))) {
            throw new IllegalArgumentException("Pinned broker costs require the single-symbol XAUUSD USD pilot");
        }
        var calibration = loadCalibration(slipCalPath, pinnedCostSha);
        SlippageCalibration slipCal = calibration == null ? null : calibration.value();

        var versions = new TreeMap<String, String>();
        String planHash = pinnedPlan == null ? hash(planPath) : CryptoHashUtils.sha256Hex(pinnedPlan);
        versions.put(planKey, planHash);
        versions.put("instruments.yaml", pinnedSpecs == null ? hash(instrumentsPath) : CryptoHashUtils.sha256Hex(pinnedSpecs));
        versions.put("alpharsix-engine-default.yaml", hash(config.resolve("alpharsix-engine-default.yaml")));
        if (calibration != null) {
            versions.put("slippage_calibration", calibration.sha256());
        }

        var registrar = train == null ? null : TrainingTickAdmission.Registrar.load(train, registrarKey);
        if (registrar != null) versions.put("train_registrar_public_key", registrar.keyHash());

        Files.createDirectory(out);
        Path quotesTmp = Files.createTempDirectory(out, ".micro-quotes-");
        var sources = new TreeMap<String, Object>();
        var specs = new TreeMap<String, InstrumentSpec>();
        var tradingDays = new TreeSet<Long>();
        var rowsBySymbol = new LinkedHashMap<String, List<MicroEventSampler.MicroWideRow>>();
        long trainStart = 0, trainEnd = 0;

        try {
            // Pass 1: Strictly causal dual-clock streaming replay + binary quote capture
            for (String symbol : plan.symbols()) {
                try (var admitted = registrar == null ? null : TrainingTickAdmission.stage(
                        train, symbol, versions.get("instruments.yaml"), registrar)) {
                    var registered = registry.require(symbol);
                    Path input = admitted == null ? null : admitted.csv();
                    String id = input == null ? "SYNTHETIC_DEMO" : "MT5_TRAIN";
                    String raw = input == null ? "generator-v1-" + plan.hours() : admitted.partition().rawSha256();
                    String specHash = versions.get("instruments.yaml");
                    ResearchPartition partition;
                    if (input == null) {
                        partition = new ResearchPartition("DEMO", id, Long.MIN_VALUE, Long.MAX_VALUE,
                                "synthetic", plan.clock(), calendarRule.name(), plan.instrumentType(), raw, specHash, symbol, Map.of());
                    } else {
                        partition = admitted.partition();
                        if (!partition.clock().equals(plan.clock()) || !partition.calendar().equals(plan.calendar())) {
                            throw new IllegalArgumentException("Partition clock/calendar mismatch for " + symbol);
                        }
                        if (trainEnd != 0 && (partition.startMs() != trainStart || partition.endMs() != trainEnd)) {
                            throw new IOException("Inconsistent training boundary " + symbol);
                        }
                        trainStart = partition.startMs();
                        trainEnd = partition.endMs();
                        versions.put(symbol + ".json", admitted.proofHash());
                        versions.put(symbol + ".json.sig", admitted.signatureHash());
                        id = partition.venue() + "/" + partition.source();
                    }
                    if (calibration != null && calibration.scope() != null) {
                        calibration.scope().verifyPartition(symbol, partition, planHash);
                    }
                    sources.put(symbol + "_proof", partition);
                    var binding = partition.bind(registered);
                    var spec = new InstrumentCatalog(List.of(binding)).resolve(binding.key(), partition.startMs()).spec();
                    if (slipCal != null && slipCal.pip_size() != null
                            && Double.compare(slipCal.pip_size(), spec.pipSize()) != 0) {
                        throw new IllegalArgumentException("Calibration pip size differs from " + symbol + " specification");
                    }
                    if (input != null && slipCal != null && (!partition.venue().equals(slipCal.venue())
                            || !partition.brokerSymbol().equals(slipCal.broker_symbol()))) {
                        throw new IllegalArgumentException("Calibration venue or broker symbol differs from signed TRAIN partition");
                    }
                    if (calibration != null && calibration.scope() != null && !"USD".equals(spec.quoteCurrency())) {
                        throw new IllegalArgumentException("Pinned broker costs require USD-quoted XAUUSD");
                    }
                    specs.put(symbol, spec);

                    var feed = input == null ? SyntheticTickFeed.defaultDemo(spec, plan.hours())
                            : new Mt5CsvTickFeed(id, input, spec, MarketRuleRegistry.clockConverter(partition.clock()),
                            (int) (plan.gapMs() / 1000L));
                    var cfg = EngineConfigLoader.loadYaml(config.resolve("alpharsix-engine-default.yaml"));
                    if (cfg.getMarketGapResetSec() * 1000L != plan.gapMs()) {
                        throw new IllegalArgumentException("Engine marketGapResetSec mismatch with plan gapMs");
                    }
                    cfg.setDailyRolloverMode(calendarRule.rolloverMode());
                    var engine = new DefaultMultiTimeframeEngine(spec, cfg);
                    var indicators = new StreamingIndicatorEngine(spec, IndicatorConfig.defaults(), List.of(), calendarRule.session());
                    var sampler = new MicroEventSampler(engine, indicators, plan.version(), raw + "|" + specHash, id);
                    if (input == null) {
                        SyntheticTickFeed.generateWarmupBars(spec).forEach(sampler::seed);
                    } else {
                        ResearchWarmupLoader.seedFromTrainPartition(train, symbol, partition, versions, sampler::seed);
                    }

                    final long startMs = trainStart, endMs = trainEnd;
                    try (feed; var quotesOut = new DataOutputStream(new BufferedOutputStream(
                            Files.newOutputStream(quotesTmp.resolve(symbol + ".bin"))))) {
                        feed.streamTicks(t -> {
                            if (!Double.isFinite(t.bid()) || !Double.isFinite(t.ask()) || t.bid() <= 0 || t.ask() < t.bid()
                                    || (input != null && (t.utcTimestampMs() < startMs || t.utcTimestampMs() >= endMs))) {
                                throw new IllegalArgumentException("Invalid training partition " + symbol);
                            }
                            try {
                                quotesOut.writeLong(t.utcTimestampMs());
                                quotesOut.writeDouble(t.bid());
                                quotesOut.writeDouble(t.ask());
                            } catch (IOException ex) {
                                throw new UncheckedIOException(ex);
                            }
                            tradingDays.add(Math.floorDiv(t.utcTimestampMs(), 86_400_000L));
                            sampler.onTick(t);
                        });
                    }
                    DataQualityStats stats = feed instanceof Mt5CsvTickFeed csv ? csv.dataQualityStats()
                            : ((SyntheticTickFeed) feed).dataQualityStats();
                    if (input != null && (!hash(input).equals(raw) || stats.forwardFilledSides() != 0
                            || stats.droppedInvalidPriceRows() != 0 || stats.droppedOutOfOrderRows() != 0
                            || stats.validTicksEmitted() == 0 || stats.totalRowsRead() != stats.validTicksEmitted())) {
                        throw new IOException("Quarantined " + symbol + " " + stats);
                    }
                    sources.put(symbol, stats);
                    rowsBySymbol.put(symbol, sampler.rows());
                }
            }

            var usedSessions = new TreeSet<String>();
            rowsBySymbol.values().forEach(rows -> rows.forEach(row -> usedSessions.add(row.session_code())));
            if (calibration != null && calibration.scope() != null) calibration.scope().requireSessions(usedSessions);

            // Pass 2: Stream micro_features.jsonl and real-Tick pre-materialized micro_labels.jsonl
            Path featuresFile = out.resolve("micro_features.jsonl");
            Path labelsFile = out.resolve("micro_labels.jsonl");
            long featureCount = 0;
            long labelCount = 0;

            try (var featWriter = Files.newBufferedWriter(featuresFile, StandardCharsets.UTF_8);
                 var labelWriter = Files.newBufferedWriter(labelsFile, StandardCharsets.UTF_8);
                 var arena = Arena.ofConfined()) {

                Map<String, AlphaSettlement.Quotes> fxCache = new HashMap<>();
                for (var entry : rowsBySymbol.entrySet()) {
                    String symbol = entry.getKey();
                    InstrumentSpec spec = specs.get(symbol);
                    AlphaSettlement.Quotes fx = null;
                    InstrumentSpec fxSpec = null;
                    if (!plan.accountCurrency().equals(spec.quoteCurrency())) {
                        String fxSym = plan.resolveFxSymbol(spec.quoteCurrency());
                        if (fxSym == null || fxSym.isBlank()) {
                            throw new IllegalArgumentException("MISSING_FX: no FX pair configured for " + symbol);
                        }
                        fxSpec = specs.get(fxSym);
                        if (!AlphaSettlement.supportsPair(fxSpec, spec.quoteCurrency(), plan.accountCurrency())) {
                            throw new IllegalArgumentException("MISSING_FX: invalid FX spec " + fxSym);
                        }
                        Path fxFile = quotesTmp.resolve(fxSym + ".bin");
                        if (!Files.isRegularFile(fxFile)) {
                            throw new IllegalArgumentException("MISSING_FX: missing FX quote file " + fxFile.getFileName());
                        }
                        fx = fxCache.computeIfAbsent(fxSym, k -> {
                            try {
                                return AlphaSettlement.Quotes.read(fxFile, arena);
                            } catch (IOException ex) {
                                throw new UncheckedIOException(ex);
                            }
                        });
                    }

                    var quotes = AlphaSettlement.Quotes.read(quotesTmp.resolve(symbol + ".bin"), arena);
                    for (var row : entry.getValue()) {
                        featWriter.write(JSON.writeValueAsString(row));
                        featWriter.newLine();
                        featureCount++;
                        for (LabelTemplate tpl : STANDARD_TEMPLATES) {
                            for (int dir : new int[]{1, -1}) {
                                var scope = calibration == null ? null : calibration.scope();
                                var lbl = evaluateMicroLabel(plan, calendarRule, spec, quotes, fx, fxSpec, row, tpl, dir, slipCal, scope);
                                if (scope != null && lbl.entry_ms() != null && lbl.exit_ms() != null) {
                                    usedSessions.add(sessionAt(lbl.entry_ms()));
                                    usedSessions.add(sessionAt(lbl.exit_ms()));
                                }
                                labelWriter.write(JSON.writeValueAsString(lbl));
                                labelWriter.newLine();
                                labelCount++;
                            }
                        }
                    }
                }
            }

            var files = new TreeMap<String, String>();
            files.put("micro_features.jsonl", hash(featuresFile));
            files.put("micro_labels.jsonl", hash(labelsFile));

            var manifest = new LinkedHashMap<String, Object>();
            manifest.put("schema", 1);
            manifest.put("kind", "MICRO_WIDE_TABLES");
            manifest.put("sweep_event_semantics", MicroEventSampler.SWEEP_EVENT_SEMANTICS);
            manifest.put("plan_file", planKey);
            manifest.put("universe_scope", plan.universeScope());
            manifest.put("plan", plan);
            manifest.put("classification", train == null ? "SYNTHETIC" : "TRAIN");
            if (train != null) {
                manifest.put("training_window", new TreeMap<>(Map.of("start_ms", trainStart, "end_ms", trainEnd)));
            }
            manifest.put("execution_cost_evidence", costEvidence(calibration, usedSessions, plan.delayMs()));
            manifest.put("config", versions);
            manifest.put("specs", specs);
            manifest.put("session", calendarRule.name());
            manifest.put("trading_days", List.copyOf(tradingDays));
            manifest.put("horizons", STANDARD_TEMPLATES.stream().map(LabelTemplate::code).toList());
            manifest.put("feature_rows", featureCount);
            manifest.put("label_rows", labelCount);
            manifest.put("sources", sources);
            manifest.put("files", files);
            JSON.writeValue(out.resolve("micro_manifest.json").toFile(), manifest);
        } finally {
            deleteRecursively(quotesTmp);
        }
    }

    private record CalibrationSnapshot(SlippageCalibration value, String sha256, BrokerCostAdmission.Scope scope) {}

    private static CalibrationSnapshot loadCalibration(Path path, String expectedPin) throws IOException {
        if (path == null) return null;
        byte[] bytes = BrokerCostAdmission.snapshot(path);
        String sha = BrokerCostAdmission.checkPin(bytes, expectedPin);
        var mapper = JsonYamlMappers.json();
        var doc = mapper.readerFor(com.fasterxml.jackson.databind.JsonNode.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .<com.fasterxml.jackson.databind.JsonNode>readValue(bytes);
        var scope = expectedPin == null ? null : BrokerCostAdmission.parse(doc);
        var data = mapper.treeToValue(doc, SlippageCalibration.class);
        if (data == null || data.sessions() == null || data.sessions().isEmpty()) {
            throw new IllegalArgumentException("Slippage calibration requires session data");
        }
        if ((data.pip_size() != null && (!Double.isFinite(data.pip_size()) || data.pip_size() <= 0))
                || (data.slippage_samples() != null && data.slippage_samples() < 0)
                || ((data.first_observed_ms() != null || data.last_observed_ms() != null)
                    && (data.first_observed_ms() == null || data.last_observed_ms() == null
                        || data.first_observed_ms() <= 0 || data.last_observed_ms() < data.first_observed_ms()))) {
            throw new IllegalArgumentException("Invalid slippage calibration units or observation bounds");
        }
        data.sessions().forEach((session, value) -> {
            if (value == null || value.normal_pips() == null || value.stress_pips() == null
                    || !Double.isFinite(value.normal_pips()) || !Double.isFinite(value.stress_pips())
                    || value.normal_pips() < 0 || value.stress_pips() < value.normal_pips()) {
                throw new IllegalArgumentException("Invalid normal/stress slippage for session " + session);
            }
        });
        return new CalibrationSnapshot(data, sha, scope);
    }

    private static Map<String, Object> costEvidence(CalibrationSnapshot calibration, Set<String> usedSessions, long exitDelayMs) {
        var info = new TreeMap<String, Object>();
        info.put("scalp_exit_delay_ms", exitDelayMs);
        if (calibration == null) {
            info.put("status", "UNCALIBRATED");
            return info;
        }
        info.put("slippage_calibration_sha256", calibration.sha256());
        var data = calibration.value();
        info.put("first_observed_ms", data.first_observed_ms());
        info.put("last_observed_ms", data.last_observed_ms());
        info.put("slippage_samples", data.slippage_samples());
        info.put("pip_size", data.pip_size());
        info.put("venue", data.venue());
        info.put("broker_symbol", data.broker_symbol());
        info.put("calibration_sessions", data.sessions());
        var scope = calibration.scope();
        if (scope == null) {
            info.put("status", "PROVIDED_UNVERIFIED");
            var missing = new TreeSet<>(usedSessions);
            missing.removeIf(session -> data.sessions().containsKey(session)
                    && !"CONFIG_DEFAULT".equals(data.sessions().get(session).source()));
            info.put("default_slippage_sessions", missing);
            return info;
        }
        info.put("status", "PINNED_SCOPE_MATCHED");
        info.put("evidence_scope", "SLIPPAGE_ONLY_NO_BROKER_ATTESTATION");
        info.put("symbol", scope.symbol());
        info.put("broker_symbol", scope.brokerSymbol());
        info.put("venue", scope.venue());
        info.put("quote_source", scope.quoteSource());
        info.put("instrument_type", scope.instrumentType());
        info.put("spec_sha256", scope.specSha256());
        info.put("plan_sha256", scope.planSha256());
        info.put("execution_evidence_sha256", scope.evidenceSha256());
        info.put("covered_sessions", new TreeSet<>(scope.sessions()));
        info.put("used_sessions", new TreeSet<>(usedSessions));
        info.put("sample_start_ms", scope.sampleStartMs());
        info.put("sample_end_ms", scope.sampleEndMs());
        info.put("coverage_start_ms", scope.coverageStartMs());
        info.put("coverage_end_ms", scope.coverageEndMs());
        return info;
    }

    static MicroLabel evaluateMicroLabel(
            Plan p, MarketRuleRegistry.CalendarRule calendarRule, InstrumentSpec spec,
            AlphaSettlement.Quotes q, AlphaSettlement.Quotes fx, InstrumentSpec fxSpec,
            MicroEventSampler.MicroWideRow row, LabelTemplate tpl, int dir, SlippageCalibration slipCal) {
        return evaluateMicroLabel(p, calendarRule, spec, q, fx, fxSpec, row, tpl, dir, slipCal, null);
    }

    private static MicroLabel evaluateMicroLabel(
            Plan p, MarketRuleRegistry.CalendarRule calendarRule, InstrumentSpec spec,
            AlphaSettlement.Quotes q, AlphaSettlement.Quotes fx, InstrumentSpec fxSpec,
            MicroEventSampler.MicroWideRow row, LabelTemplate tpl, int dir, SlippageCalibration slipCal,
            BrokerCostAdmission.Scope scope) {
        String costVersion = switch (p.resolvedFeeModel()) {
            case PER_LOT -> p.hasExplicitTaxesOrFinancing() ? "linear-v2" : "linear-v1";
            case BPS_OF_NOTIONAL -> p.hasExplicitTaxesOrFinancing() ? "linear-bps-v2" : "linear-bps-v1";
        };
        if (row.execution_halt()) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "HALT");
        }
        double atr = Math.max(row.atr1m(), spec.priceEpsilon());
        var closures = p.marketClosures();
        long start = row.signal_available_ms() + p.delayMs();
        long a = Math.max(row.decision_seq(), q.first(start));
        if (a >= q.size() || q.time(a) - start > p.maxAgeMs()) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MISSING_ENTRY");
        }
        if (MarketRuleRegistry.isClosedAt(q.time(a), closures)) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MARKET_CLOSED");
        }

        // Resolve entry tick & fill price (market vs penetration-verified limit pullback)
        long entryIdx = a;
        double entryPx = q.price(a, dir > 0);
        if ("LIMIT_PULLBACK".equals(tpl.method())) {
            double limitPx = entryPx - dir * tpl.limitPullbackAtr() * atr;
            double eps = spec.priceEpsilon();
            long waitEnd = q.time(a) + tpl.limitWaitMs();
            long filledIdx = -1L;
            for (long j = a + 1; j < q.size(); j++) {
                if (q.time(j) - q.time(j - 1) > p.gapMs()) {
                    return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "GAP");
                }
                if (q.time(j) > waitEnd) break;
                if (MarketRuleRegistry.isClosedAt(q.time(j), closures)) {
                    return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MARKET_CLOSED");
                }
                // Strict penetration check: real executable opposite quote must strictly cross limitPx by >= eps
                double touchPx = q.price(j, dir > 0);
                boolean penetrated = dir > 0 ? (touchPx <= limitPx - eps) : (touchPx >= limitPx + eps);
                if (penetrated) {
                    filledIdx = j;
                    break;
                }
            }
            if (filledIdx < 0) {
                return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "UNFILLED", "LIMIT_TIMEOUT");
            }
            entryIdx = filledIdx;
            entryPx = limitPx;
        }

        long entryTime = q.time(entryIdx);
        double entryMid = 0.5 * (q.price(entryIdx, false) + q.price(entryIdx, true));
        long end = entryTime + tpl.durationMs();
        if ("PATH".equals(tpl.method()) && MarketRuleRegistry.overlapsClosure(entryTime, end, closures)) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MARKET_CLOSED");
        }

        double mfe = 0.0;
        double mae = 0.0;
        long timeToMfeMs = 0L;
        long timeToMaeMs = 0L;
        String exitReason = "TIME_STOP";
        boolean useStops = !"PATH".equals(tpl.method());
        double stopMove = useStops && Double.isFinite(tpl.slAtr()) ? -tpl.slAtr() : Double.NEGATIVE_INFINITY;
        boolean beActivated = false;

        long i = entryIdx + ("LIMIT_PULLBACK".equals(tpl.method()) ? 1L : 0L);
        if (i >= q.size()) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "INCOMPLETE");
        }
        for (; i < q.size(); ++i) {
            if (i > entryIdx && q.time(i) - q.time(i - 1) > p.gapMs()) {
                return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "GAP");
            }
            if (q.time(i) > end + p.maxAgeMs()) {
                return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MISSING_EXIT");
            }
            double execPx = q.price(i, dir < 0);
            double move = dir * (execPx - entryPx) / atr;
            long elapsed = q.time(i) - entryTime;
            if (move > mfe) {
                mfe = move;
                timeToMfeMs = elapsed;
            }
            if (move < mae) {
                mae = move;
                timeToMaeMs = elapsed;
            }
            if (useStops && i > entryIdx) {
                if (Double.isFinite(tpl.beTriggerAtr()) && mfe >= tpl.beTriggerAtr()) {
                    beActivated = true;
                    stopMove = Math.max(stopMove, 0.05);
                }
                if (beActivated && Double.isFinite(tpl.trailDistAtr())) {
                    stopMove = Math.max(stopMove, mfe - tpl.trailDistAtr());
                }
                if (move <= stopMove) {
                    exitReason = stopMove > 0.05 ? "TRAIL_STOP" : (stopMove >= 0.0 ? "BREAKEVEN" : "STOP_LOSS");
                    break;
                }
                if (Double.isFinite(tpl.tpAtr()) && move >= tpl.tpAtr()) {
                    exitReason = "TAKE_PROFIT";
                    break;
                }
            }
            if (q.time(i) >= end) {
                exitReason = "PATH".equals(tpl.method()) ? "HORIZON" : "TIME_STOP";
                break;
            }
        }
        if (i >= q.size()) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "INCOMPLETE");
        }
        long exitTrigger = q.time(i);
        if ("SCALP_ASYM".equals(tpl.code()) && p.delayMs() > 0) {
            long target = exitTrigger + p.delayMs();
            long fill = q.first(target);
            if (fill >= q.size() || q.time(fill) - target > p.maxAgeMs()) {
                return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MISSING_DELAYED_EXIT");
            }
            for (long j = i + 1; j <= fill; j++) {
                if (q.time(j) - q.time(j - 1) > p.gapMs()) {
                    return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "GAP");
                }
            }
            i = fill;
        }
        long exitTime = q.time(i);
        if (MarketRuleRegistry.isClosedAt(exitTime, closures)
                || MarketRuleRegistry.overlapsClosure(entryTime, exitTime, closures)) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MARKET_CLOSED");
        }

        double exitPx = q.price(i, dir < 0);
        double exitMid = 0.5 * (q.price(i, false) + q.price(i, true));
        BigDecimal f0, f1;
        if (p.accountCurrency().equals(spec.quoteCurrency())) {
            f0 = ONE;
            f1 = ONE;
        } else {
            if (fx == null || fxSpec == null) {
                return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MISSING_FX");
            }
            f0 = fx.convertToAccount(fxSpec, spec.quoteCurrency(), p.accountCurrency(), entryTime, p.maxAgeMs());
            f1 = fx.convertToAccount(fxSpec, spec.quoteCurrency(), p.accountCurrency(), exitTime, p.maxAgeMs());
            if (f0 == null || f1 == null) {
                return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MISSING_FX");
            }
        }
        int rolloverDays = MarketRuleRegistry.countRolloverDays(entryTime, exitTime, calendarRule.session(), p.resolvedTripleDay());
        BigDecimal finRate = p.financingRateForDirection(dir);
        if (rolloverDays > 0 && finRate == null && p.requireExplicitFinancing()) {
            return excluded(row, tpl, dir, costVersion, p.accountCurrency(), "EXCLUDED", "MISSING_FINANCING");
        }
        BigDecimal effectiveFin = finRate == null ? ZERO : finRate;
        boolean explicitV2 = p.hasExplicitTaxesOrFinancing();
        FeeModel feeModel = p.resolvedFeeModel();
        BigDecimal feeRate = feeModel == FeeModel.PER_LOT ? valueOf(spec.commissionPerLotUsd()) : p.feeBps();

        boolean limit = "LIMIT_PULLBACK".equals(tpl.method());
        double normalSlip;
        double stressSlip;
        if (scope == null) {
            double slipScale = limit ? 0.5 : 1.0; // Legacy research: signal-session rates, assumed maker entry for limits.
            normalSlip = slipScale * (slipCal == null ? spec.defaultSlippageNormalPips()
                    : slipCal.normalPips(row.session_code(), spec.defaultSlippageNormalPips()));
            stressSlip = slipScale * (slipCal == null ? spec.defaultSlippageStressPips()
                    : slipCal.stressPips(row.session_code(), spec.defaultSlippageStressPips()));
        } else {
            String entrySession = sessionAt(entryTime), exitSession = sessionAt(exitTime);
            scope.requireSession(entrySession);
            scope.requireSession(exitSession);
            normalSlip = twoLegPips(slipCal, entrySession, exitSession, limit, false);
            stressSlip = twoLegPips(slipCal, entrySession, exitSession, limit, true);
        }

        double zeroBps = settleBps(row.row_id(), tpl.method(), "ZERO", dir, entryPx, exitPx, p, spec, f1, f0,
                0.0, feeModel, feeRate, effectiveFin, rolloverDays, explicitV2);
        double normalBps = settleBps(row.row_id(), tpl.method(), "NORMAL", dir, entryPx, exitPx, p, spec, f1, f0,
                normalSlip, feeModel, feeRate, effectiveFin, rolloverDays, explicitV2);
        double stressBps = settleBps(row.row_id(), tpl.method(), "STRESS", dir, entryPx, exitPx, p, spec, f1, f0,
                stressSlip, feeModel, feeRate, effectiveFin, rolloverDays, explicitV2);

        return new MicroLabel(
                row.row_id(), row.instrument_id(), tpl.code(), tpl.method(), dir,
                costVersion, p.accountCurrency(), true,
                entryTime, exitTime, exitTime, entryPx, exitPx,
                (exitMid - entryMid) / entryMid,
                dir * (exitPx - entryPx) / entryPx,
                mfe, mae, timeToMfeMs, timeToMaeMs, exitReason, rolloverDays,
                zeroBps, normalBps, stressBps,
                "OK", "", exitTrigger
        );
    }

    private static String sessionAt(long utcMs) {
        int hour = (int) (Math.floorMod(utcMs, 86_400_000L) / 3_600_000L);
        return MicroEventSampler.sessionCodeForUtcHour(hour);
    }

    static double twoLegPips(SlippageCalibration calibration, String entry, String exit, boolean limit, boolean stress) {
        var entryRates = calibration.sessions().get(entry);
        var exitRates = calibration.sessions().get(exit);
        // USD-only pinned scope: settlement charges its argument on both legs, so take half the sum.
        double exitRate = stress ? exitRates.stress_pips() : exitRates.normal_pips();
        double entryRate = limit ? 0.0 : (stress ? entryRates.stress_pips() : entryRates.normal_pips());
        return entryRate * 0.5 + exitRate * 0.5;
    }

    private static double settleBps(String id, String method, String scenario, int dir, double entry, double exit,
                                    Plan p, InstrumentSpec spec, BigDecimal f1, BigDecimal f0, double slipPips,
                                    FeeModel feeModel, BigDecimal feeRate, BigDecimal finRate,
                                    int rolloverDays, boolean explicitV2) {
        var ledger = AlphaSettlement.settle(id, method, scenario, dir, valueOf(entry), valueOf(exit),
                p.quantity(), valueOf(spec.contractSize()), f1, f0,
                valueOf(slipPips).multiply(valueOf(spec.pipSize())),
                feeModel, feeRate, p.accountCurrency(), p.taxBps(), finRate, rolloverDays, explicitV2);
        return new BigDecimal(ledger.net_return()).movePointRight(4).doubleValue();
    }

    private static MicroLabel excluded(MicroEventSampler.MicroWideRow row, LabelTemplate tpl, int dir,
                                       String costVersion, String accountCcy, String status, String reason) {
        return new MicroLabel(
                row.row_id(), row.instrument_id(), tpl.code(), tpl.method(), dir,
                costVersion, accountCcy, false,
                null, null, null, null, null,
                null, null, null, null, null, null, "", null,
                null, null, null,
                status, reason, null
        );
    }

    private static Path resolvePlanPath(Path config, String planArg) {
        if (planArg == null || planArg.isBlank()) {
            return config.resolve(DEFAULT_PLAN_FILE);
        }
        Path candidate = Path.of(planArg);
        if (candidate.isAbsolute() || Files.isRegularFile(candidate)) {
            return candidate;
        }
        return config.resolve(planArg);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        }
    }
}
