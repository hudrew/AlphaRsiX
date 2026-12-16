package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.quant.alpharsix.backtest.loader.*;
import com.quant.alpharsix.common.model.*;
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
import static com.quant.alpharsix.common.enums.Timeframe.M5;
import static java.math.BigDecimal.*;

/**
 * One-pass Java wide-table + pre-materialized real-Tick label exporter (09 §3.1 / 10 §4).
 *
 * Exports:
 *   - base_features.jsonl : full-precision causal M5-close wide table (all 8 timeframes + indicators + VPVR + key levels + order flow)
 *   - base_labels.jsonl   : pre-materialized executable real-Tick labels for both directions (+1/-1) across M5x3, M5x6, M5x12, M5x3_BARRIER
 *   - wide_manifest.json  : provenance, plan, trading_days, horizons, row counts, and SHA-256 digests
 *
 * Never reads HOLDOUT/BLIND partitions and never alters legacy AlphaReplay outputs.
 */
public final class BaseTableExporter {
    record HorizonSpec(String code, int m5Bars, String method) {}

    static final List<HorizonSpec> STANDARD_HORIZONS = List.of(
            new HorizonSpec("M5x3", 3, "FIXED"),
            new HorizonSpec("M5x6", 6, "FIXED"),
            new HorizonSpec("M5x12", 12, "FIXED"),
            new HorizonSpec("M5x3_BARRIER", 3, "BARRIER")
    );

    record PreMaterializedLabel(
            String row_id,
            String instrument_id,
            String horizon,
            String method,
            int direction,
            String cost_version,
            String account_ccy,
            Long entry_ms,
            Long exit_ms,
            Long label_available_ms,
            Double entry_px,
            Double exit_px,
            Double mid_return,
            Double forward_return,
            Double mfe_atr,
            Double mae_atr,
            Integer rollover_days,
            Double zero_bps,
            Double normal_bps,
            Double stress_bps,
            String status,
            String reason_code
    ) {}

    public static void main(String[] args) throws Exception {
        run(args, System.getenv(TrainingTickAdmission.KEY_SETTING));
    }

    static void run(String[] args, String registrarKey) throws Exception {
        String planArg = null;
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--plan".equals(arg)) {
                if (i + 1 >= args.length) throw new IllegalArgumentException("Missing value for --plan");
                planArg = args[++i];
            } else if (arg.startsWith("--plan=")) {
                planArg = arg.substring("--plan=".length());
            } else {
                positional.add(arg);
            }
        }
        if (positional.size() < 2 || positional.size() > 3) {
            throw new IllegalArgumentException("BaseTableExporter [--plan FILE] CONFIG NEW_OUTPUT [TRAIN_DIRECTORY]");
        }
        var config = Path.of(positional.get(0));
        var out = Path.of(positional.get(1));
        var train = positional.size() == 3 ? Path.of(positional.get(2)) : null;
        export(config, out, train, planArg, registrarKey);
    }

    private static void export(Path config, Path out, Path train, String planArg, String registrarKey) throws Exception {
        Path planPath = resolvePlanPath(config, planArg);
        String planKey = planPath.getFileName().toString();
        var plan = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml().readValue(planPath.toFile(), Plan.class);
        var calendarRule = MarketRuleRegistry.requireCalendar(plan.calendar());
        var registry = InstrumentRegistry.loadYaml(config.resolve("instruments.yaml"));

        var versions = new TreeMap<String, String>();
        versions.put(planKey, hash(planPath));
        for (String file : List.of("instruments.yaml", "alpharsix-engine-default.yaml")) {
            versions.put(file, hash(config.resolve(file)));
        }

        var registrar = train == null ? null : TrainingTickAdmission.Registrar.load(
                train, registrarKey);
        if (registrar != null) versions.put("train_registrar_public_key", registrar.keyHash());
        Files.createDirectory(out);
        Path quotesTmp = Files.createTempDirectory(out, ".quotes-");
        var sources = new TreeMap<String, Object>();
        var specs = new TreeMap<String, InstrumentSpec>();
        var tradingDays = new TreeSet<Long>();
        var rowsBySymbol = new LinkedHashMap<String, List<BaseFeatureSampler.WideRow>>();
        long trainStart = 0, trainEnd = 0;

        try {
            // Pass 1: Strictly causal streaming replay + binary quote capture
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
                    sources.put(symbol + "_proof", partition);
                    var binding = partition.bind(registered);
                    var spec = new InstrumentCatalog(List.of(binding)).resolve(binding.key(), partition.startMs()).spec();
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
                    var sampler = new BaseFeatureSampler(engine, indicators, plan.version(), raw + "|" + specHash, id, plan.maxAgeMs());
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

            // Pass 2: Stream out base_features.jsonl and pre-materialized real-Tick base_labels.jsonl
            Path featuresFile = out.resolve("base_features.jsonl");
            Path labelsFile = out.resolve("base_labels.jsonl");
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
                        fx = fxCache.get(fxSym);
                        if (fx == null) {
                            fx = AlphaSettlement.Quotes.read(fxFile, arena);
                            fxCache.put(fxSym, fx);
                        }
                    }

                    var quotes = AlphaSettlement.Quotes.read(quotesTmp.resolve(symbol + ".bin"), arena);
                    for (var row : entry.getValue()) {
                        featWriter.write(JSON.writeValueAsString(row));
                        featWriter.newLine();
                        featureCount++;
                        for (HorizonSpec hz : STANDARD_HORIZONS) {
                            for (int dir : new int[]{1, -1}) {
                                var lbl = evaluateWideLabel(plan, calendarRule, spec, quotes, fx, fxSpec, row, hz, dir);
                                labelWriter.write(JSON.writeValueAsString(lbl));
                                labelWriter.newLine();
                                labelCount++;
                            }
                        }
                    }
                }
            }

            var files = new TreeMap<String, String>();
            files.put("base_features.jsonl", hash(featuresFile));
            files.put("base_labels.jsonl", hash(labelsFile));

            var manifest = new LinkedHashMap<String, Object>();
            manifest.put("schema", 1);
            manifest.put("kind", "WIDE_BASE_TABLES");
            manifest.put("plan_file", planKey);
            manifest.put("universe_scope", plan.universeScope());
            manifest.put("plan", plan);
            manifest.put("classification", train == null ? "SYNTHETIC" : "TRAIN");
            manifest.put("config", versions);
            manifest.put("specs", specs);
            manifest.put("session", calendarRule.name());
            manifest.put("trading_days", List.copyOf(tradingDays));
            manifest.put("horizons", STANDARD_HORIZONS.stream().map(HorizonSpec::code).toList());
            manifest.put("feature_rows", featureCount);
            manifest.put("label_rows", labelCount);
            manifest.put("sources", sources);
            manifest.put("files", files);
            JSON.writeValue(out.resolve("wide_manifest.json").toFile(), manifest);
        } finally {
            deleteRecursively(quotesTmp);
        }
    }

    private static PreMaterializedLabel evaluateWideLabel(
            Plan p, MarketRuleRegistry.CalendarRule calendarRule, InstrumentSpec spec,
            AlphaSettlement.Quotes q, AlphaSettlement.Quotes fx, InstrumentSpec fxSpec,
            BaseFeatureSampler.WideRow row, HorizonSpec hz, int dir) {
        String costVersion = switch (p.resolvedFeeModel()) {
            case PER_LOT -> p.hasExplicitTaxesOrFinancing() ? "linear-v2" : "linear-v1";
            case BPS_OF_NOTIONAL -> p.hasExplicitTaxesOrFinancing() ? "linear-bps-v2" : "linear-bps-v1";
        };
        if (row.execution_halt()) {
            return excluded(row, hz, dir, costVersion, p.accountCurrency(), "HALT");
        }
        long m5Ms = M5.durationMs();
        long start = row.signal_available_ms() + p.delayMs();
        long end = row.bar_close_ms() + hz.m5Bars() * m5Ms;
        var closures = p.marketClosures();
        if ("FIXED".equals(hz.method()) && MarketRuleRegistry.overlapsClosure(row.bar_close_ms(), end, closures)) {
            return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MARKET_CLOSED");
        }
        long a = Math.max(row.decision_seq(), q.first(start));
        if (a >= q.size() || q.time(a) - start > p.maxAgeMs() || q.time(a) >= end) {
            return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MISSING_ENTRY");
        }
        long entryTime = q.time(a);
        if (MarketRuleRegistry.isClosedAt(entryTime, closures)) {
            return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MARKET_CLOSED");
        }
        double entry = q.price(a, dir > 0);
        double entryMid = (q.price(a, false) + q.price(a, true)) / 2.0;
        double mfe = 0, mae = 0;
        long i = a;
        for (; i < q.size(); ++i) {
            if (i > a && q.time(i) - q.time(i - 1) > p.gapMs()) {
                return excluded(row, hz, dir, costVersion, p.accountCurrency(), "GAP");
            }
            if (q.time(i) > end + p.maxAgeMs()) {
                return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MISSING_EXIT");
            }
            double move = dir * (q.price(i, dir < 0) - entry) / row.m5_atr();
            mfe = Math.max(mfe, move);
            mae = Math.min(mae, move);
            if (q.time(i) >= end || ("BARRIER".equals(hz.method()) && Math.abs(move) >= p.barrierAtr())) {
                break;
            }
        }
        if (i >= q.size()) {
            return excluded(row, hz, dir, costVersion, p.accountCurrency(), "INCOMPLETE");
        }
        long exitTime = q.time(i);
        if (MarketRuleRegistry.isClosedAt(exitTime, closures)
                || MarketRuleRegistry.overlapsClosure(row.bar_close_ms(), exitTime, closures)) {
            return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MARKET_CLOSED");
        }
        int requiredBars = "FIXED".equals(hz.method()) ? hz.m5Bars()
                : (int) Math.min(hz.m5Bars(), Math.max(1L, ((exitTime - row.bar_close_ms()) / m5Ms) + 1L));
        for (int k = 0; k < requiredBars; k++) {
            long barStart = row.bar_close_ms() + k * m5Ms;
            if (!q.hasQuoteInInterval(barStart, barStart + m5Ms)) {
                return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MISSING_M5_BAR");
            }
        }
        double exit = q.price(i, dir < 0);
        double exitMid = (q.price(i, false) + q.price(i, true)) / 2.0;
        BigDecimal f0, f1;
        if (p.accountCurrency().equals(spec.quoteCurrency())) {
            f0 = ONE;
            f1 = ONE;
        } else {
            if (fx == null || fxSpec == null) {
                return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MISSING_FX");
            }
            f0 = fx.convertToAccount(fxSpec, spec.quoteCurrency(), p.accountCurrency(), entryTime, p.maxAgeMs());
            f1 = fx.convertToAccount(fxSpec, spec.quoteCurrency(), p.accountCurrency(), exitTime, p.maxAgeMs());
            if (f0 == null || f1 == null) {
                return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MISSING_FX");
            }
        }
        int rolloverDays = MarketRuleRegistry.countRolloverDays(entryTime, exitTime, calendarRule.session(), p.resolvedTripleDay());
        BigDecimal finRate = p.financingRateForDirection(dir);
        if (rolloverDays > 0 && finRate == null && p.requireExplicitFinancing()) {
            return excluded(row, hz, dir, costVersion, p.accountCurrency(), "MISSING_FINANCING");
        }
        BigDecimal effectiveFin = finRate == null ? ZERO : finRate;
        boolean explicitV2 = p.hasExplicitTaxesOrFinancing();
        FeeModel feeModel = p.resolvedFeeModel();
        BigDecimal feeRate = feeModel == FeeModel.PER_LOT ? valueOf(spec.commissionPerLotUsd()) : p.feeBps();

        double zeroBps = settleBps(row.row_id(), hz.method(), "ZERO", dir, entry, exit, p, spec, f1, f0, 0.0,
                feeModel, feeRate, effectiveFin, rolloverDays, explicitV2);
        double normalBps = settleBps(row.row_id(), hz.method(), "NORMAL", dir, entry, exit, p, spec, f1, f0,
                spec.defaultSlippageNormalPips(), feeModel, feeRate, effectiveFin, rolloverDays, explicitV2);
        double stressBps = settleBps(row.row_id(), hz.method(), "STRESS", dir, entry, exit, p, spec, f1, f0,
                spec.defaultSlippageStressPips(), feeModel, feeRate, effectiveFin, rolloverDays, explicitV2);

        return new PreMaterializedLabel(
                row.row_id(), row.instrument_id(), hz.code(), hz.method(), dir,
                costVersion, p.accountCurrency(),
                entryTime, exitTime, exitTime, entry, exit,
                (exitMid - entryMid) / entryMid,
                dir * (exit - entry) / entry,
                mfe, mae, rolloverDays,
                zeroBps, normalBps, stressBps,
                "OK", ""
        );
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

    private static PreMaterializedLabel excluded(BaseFeatureSampler.WideRow row, HorizonSpec hz, int dir,
                                                 String costVersion, String accountCcy, String reason) {
        return new PreMaterializedLabel(
                row.row_id(), row.instrument_id(), hz.code(), hz.method(), dir,
                costVersion, accountCcy,
                null, null, null, null, null,
                null, null, null, null, null,
                null, null, null,
                "EXCLUDED", reason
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
