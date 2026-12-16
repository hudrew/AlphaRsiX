package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.quant.alpharsix.backtest.loader.*;
import com.quant.alpharsix.common.model.*;

import com.quant.alpharsix.engine.detector.DefaultMultiTimeframeEngine;
import com.quant.alpharsix.indicator.StreamingIndicatorEngine;
import com.quant.alpharsix.indicator.config.IndicatorConfig;

import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.security.*;
import java.time.DayOfWeek;
import java.util.*;

import static com.quant.alpharsix.common.enums.Timeframe.*;

/** Offline development replay. No service, outbound notifier, holdout or AI inputs. */
public final class AlphaReplay {
    static final ObjectMapper JSON = com.quant.alpharsix.ai.util.JsonYamlMappers.orderedJson();
    static final String DEFAULT_PLAN_FILE = "alpha-001.yaml";
    private static final String FROZEN_ALPHA_001_SHA256 =
            "bbc5243cc2ebc2ea23511ad3912d5f1f7bd02f36ba20d1819da58f95b42ea4fb";
    static final String SYMBOL_PATTERN = "[A-Z0-9._-]{2,24}";
    static final String CURRENCY_PATTERN = "[A-Z]{3,10}";

    enum FeeModel {
        PER_LOT,
        BPS_OF_NOTIONAL
    }

    /** Scheduled holiday, early-close, or market halt interval [startMs, endMs) in UTC ms. */
    public record MarketClosure(long startMs, long endMs, String reason) {
        public MarketClosure {
            if (startMs >= endMs || reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("Invalid market closure interval");
            }
        }
    }

    public record Plan(List<String> symbols, String version, int hours, long delayMs, long maxAgeMs,
                long gapMs, BigDecimal quantity, double barrierAtr, String fxSymbol,
                int seed, int draws, int minimumBlocks, int minimumGroup, double minimumCoverage,
                String accountCurrency, Map<String, String> fxPairs, String feeModel,
                BigDecimal feeBps, String clock, String calendar, String instrumentType,
                List<MarketClosure> marketClosures, BigDecimal taxBps,
                BigDecimal financingLongPerLotPerDayUsd, BigDecimal financingShortPerLotPerDayUsd,
                String financingTripleDay, Boolean requireExplicitFinancingOnRollover,
                Double minEconomicDeltaBp, List<Integer> staticSessionUtcHours,
                Double alphaLevel, Double minValidBootstrapRatio) {
        public static final List<Integer> DEFAULT_STATIC_SESSION_UTC_HOURS = List.of(7, 8, 9, 10, 11, 12, 13, 14, 15, 16);

        public Plan(List<String> symbols, String version, int hours, long delayMs, long maxAgeMs,
             long gapMs, BigDecimal quantity, double barrierAtr, String fxSymbol,
             int seed, int draws, int minimumBlocks, int minimumGroup, double minimumCoverage,
             String accountCurrency, Map<String, String> fxPairs, String feeModel,
             BigDecimal feeBps, String clock, String calendar, String instrumentType) {
            this(symbols, version, hours, delayMs, maxAgeMs, gapMs, quantity, barrierAtr, fxSymbol,
                    seed, draws, minimumBlocks, minimumGroup, minimumCoverage, accountCurrency, fxPairs,
                    feeModel, feeBps, clock, calendar, instrumentType,
                    List.of(), BigDecimal.ZERO, null, null, null, false, 0.0,
                    DEFAULT_STATIC_SESSION_UTC_HOURS, 0.05, 0.95);
        }

        public Plan {
            accountCurrency = (accountCurrency == null || accountCurrency.isBlank()) ? "USD" : accountCurrency;
            fxPairs = fxPairs == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(fxPairs));
            feeModel = (feeModel == null || feeModel.isBlank()) ? FeeModel.PER_LOT.name() : feeModel;
            feeBps = feeBps == null ? BigDecimal.ZERO : feeBps;
            clock = (clock == null || clock.isBlank()) ? "US_DST_EET" : clock;
            calendar = (calendar == null || calendar.isBlank()) ? "NY_17_V2" : calendar;
            instrumentType = (instrumentType == null || instrumentType.isBlank()) ? "SPOT" : instrumentType;
            fxSymbol = (fxSymbol == null || fxSymbol.isBlank()) ? null : fxSymbol;
            marketClosures = marketClosures == null ? List.of() : List.copyOf(marketClosures);
            taxBps = taxBps == null ? BigDecimal.ZERO : taxBps;
            financingTripleDay = (financingTripleDay == null || financingTripleDay.isBlank())
                    ? null : financingTripleDay.trim().toUpperCase(Locale.ROOT);
            requireExplicitFinancingOnRollover = requireExplicitFinancingOnRollover != null && requireExplicitFinancingOnRollover;
            minEconomicDeltaBp = minEconomicDeltaBp == null ? 0.0 : minEconomicDeltaBp;
            staticSessionUtcHours = (staticSessionUtcHours == null || staticSessionUtcHours.isEmpty())
                    ? DEFAULT_STATIC_SESSION_UTC_HOURS : List.copyOf(new TreeSet<>(staticSessionUtcHours));
            alphaLevel = alphaLevel == null ? 0.05 : alphaLevel;
            minValidBootstrapRatio = minValidBootstrapRatio == null ? 0.95 : minValidBootstrapRatio;

            if (symbols == null || symbols.isEmpty() || Set.copyOf(symbols).size() != symbols.size()
                    || symbols.stream().anyMatch(s -> s == null || !s.matches(SYMBOL_PATTERN))
                    || (fxSymbol != null && !fxSymbol.matches(SYMBOL_PATTERN))
                    || !accountCurrency.matches(CURRENCY_PATTERN)
                    || fxPairs.entrySet().stream().anyMatch(e -> e.getKey() == null || !e.getKey().matches(CURRENCY_PATTERN)
                    || e.getValue() == null || !e.getValue().matches(SYMBOL_PATTERN))
                    || version == null || version.isBlank()
                    || hours < 1 || hours > 120 || delayMs < 0 || delayMs >= M5.durationMs()
                    || maxAgeMs <= 0 || maxAgeMs >= M5.durationMs() || gapMs != M5.durationMs()
                    || quantity == null || quantity.signum() <= 0 || barrierAtr <= 0 || draws < 100
                    || feeBps.signum() < 0 || taxBps.signum() < 0
                    || !Double.isFinite(minEconomicDeltaBp) || minEconomicDeltaBp < 0.0
                    || !Double.isFinite(alphaLevel) || alphaLevel <= 0.0 || alphaLevel > 0.5
                    || !Double.isFinite(minValidBootstrapRatio) || minValidBootstrapRatio <= 0.0 || minValidBootstrapRatio > 1.0
                    || staticSessionUtcHours.stream().anyMatch(h -> h == null || h < 0 || h > 23)
                    || minimumGroup < 2 || minimumBlocks < 2 || minimumCoverage < 0 || minimumCoverage > 1)
                throw new IllegalArgumentException("Invalid ALPHA research plan");
            symbols = List.copyOf(symbols);
            FeeModel.valueOf(feeModel);
            MarketRuleRegistry.requireClock(clock);
            MarketRuleRegistry.requireCalendar(calendar);
            MarketRuleRegistry.requireInstrumentType(instrumentType);
            if (financingTripleDay != null) {
                DayOfWeek.valueOf(financingTripleDay);
            }
        }

        String universeScope() {
            return symbols.size() == 1 ? "SINGLE_INSTRUMENT_PILOT" : "MULTI_SYMBOL_FAMILY";
        }

        FeeModel resolvedFeeModel() {
            return FeeModel.valueOf(feeModel);
        }

        DayOfWeek resolvedTripleDay() {
            return financingTripleDay == null ? null : DayOfWeek.valueOf(financingTripleDay);
        }

        boolean requireExplicitFinancing() {
            return Boolean.TRUE.equals(requireExplicitFinancingOnRollover);
        }

        BigDecimal financingRateForDirection(int direction) {
            return direction > 0 ? financingLongPerLotPerDayUsd : financingShortPerLotPerDayUsd;
        }

        boolean hasExplicitTaxesOrFinancing() {
            return taxBps.signum() != 0
                    || (financingLongPerLotPerDayUsd != null && financingLongPerLotPerDayUsd.signum() != 0)
                    || (financingShortPerLotPerDayUsd != null && financingShortPerLotPerDayUsd.signum() != 0);
        }

        String resolveFxSymbol(String quoteCurrency) {
            if (accountCurrency.equals(quoteCurrency)) return null;
            String mapped = fxPairs.get(quoteCurrency);
            if (mapped != null && !mapped.isBlank()) return mapped;
            return fxSymbol;
        }

        /** Broker-neutral default XAUUSD pilot plan used when no persisted YAML exists yet. */
        public static Plan defaultGenericXauusdPlan() {
            return new Plan(
                    List.of("XAUUSD"), "alpha-001-xauusd-real-v1", 72, 250L, 5000L, 300_000L,
                    BigDecimal.ONE, 1.5, null,
                    1729, 2000, 60, 50, 0.10,
                    "USD", Map.of(), FeeModel.PER_LOT.name(), BigDecimal.ZERO,
                    "US_DST_EET", "NY_17_V2", "SPOT",
                    List.of(
                            new MarketClosure(1735689600000L, 1735772400000L, "2025-01-01 New Year's Day"),
                            new MarketClosure(1744934400000L, 1745013600000L, "2025-04-18 Good Friday"),
                            new MarketClosure(1766620800000L, 1766703600000L, "2025-12-25 Christmas Day"),
                            new MarketClosure(1767225600000L, 1767308400000L, "2026-01-01 New Year's Day"),
                            new MarketClosure(1775174400000L, 1775253600000L, "2026-04-03 Good Friday"),
                            new MarketClosure(1798156800000L, 1798239600000L, "2026-12-25 Christmas Day")
                    ),
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "WEDNESDAY", false,
                    2.0, DEFAULT_STATIC_SESSION_UTC_HOURS, 0.05, 0.95
            );
        }
    }

    static MessageDigest sha() {
        return com.quant.alpharsix.common.util.CryptoHashUtils.newSha256();
    }

    static String hash(Path path) throws IOException {
        return com.quant.alpharsix.common.util.CryptoHashUtils.sha256Hex(path);
    }

    public static void main(String[] args) throws Exception {
        run(args, System.getenv(TrainingTickAdmission.KEY_SETTING));
    }

    static void run(String[] args, String registrarKey) throws Exception {
        String planArg = null;
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--plan".equals(arg)) {
                if (i + 1 >= args.length)
                    throw new IllegalArgumentException("Missing value for --plan");
                planArg = args[++i];
            } else if (arg.startsWith("--plan=")) {
                planArg = arg.substring("--plan=".length());
            } else {
                positional.add(arg);
            }
        }
        if (positional.size() < 2 || positional.size() > 3)
            throw new IllegalArgumentException("AlphaReplay [--plan FILE] CONFIG NEW_OUTPUT [TRAIN_DIRECTORY]");
        var config = Path.of(positional.get(0));
        var out = Path.of(positional.get(1));
        var train = positional.size() == 3 ? Path.of(positional.get(2)) : null;
        Path planPath = resolvePlanPath(config, planArg);
        String planKey = planPath.getFileName().toString();

        var plan = com.quant.alpharsix.ai.util.JsonYamlMappers.yaml().readValue(planPath.toFile(), Plan.class);
        var calendarRule = MarketRuleRegistry.requireCalendar(plan.calendar());
        var registry = InstrumentRegistry.loadYaml(config.resolve("instruments.yaml"));
        var versions = new TreeMap<String, String>();
        String planHash = hash(planPath);
        versions.put(planKey, planHash);
        boolean frozenSynthetic = train == null && DEFAULT_PLAN_FILE.equals(planKey)
                && FROZEN_ALPHA_001_SHA256.equals(planHash);
        for (String file : List.of("instruments.yaml", "alpharsix-engine-default.yaml"))
            versions.put(file, hash(config.resolve(file)));
        var sources = new TreeMap<String, Object>();
        var specs = new TreeMap<String, InstrumentSpec>();
        var tradingDays = new TreeSet<Long>();
        long trainStart = 0, trainEnd = 0;
        var registrar = train == null ? null : TrainingTickAdmission.Registrar.load(
                train, registrarKey);
        if (registrar != null) versions.put("train_registrar_public_key", registrar.keyHash());
        Files.createDirectory(out);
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
                    if (!partition.clock().equals(plan.clock()) || !partition.calendar().equals(plan.calendar()))
                        throw new IllegalArgumentException("Partition clock/calendar mismatch for " + symbol);
                    if (trainEnd != 0 && (partition.startMs() != trainStart || partition.endMs() != trainEnd))
                        throw new IOException("Inconsistent training boundary " + symbol);
                    trainStart = partition.startMs();
                    trainEnd = partition.endMs();
                    versions.put(symbol + ".json", admitted.proofHash());
                    versions.put(symbol + ".json.sig", admitted.signatureHash());
                    id = partition.venue() + "/" + partition.source();
                }
                sources.put(symbol + "_proof", partition);
                var binding = partition.bind(registered);
                var catalog = new InstrumentCatalog(List.of(binding));
                var spec = catalog.resolve(binding.key(), partition.startMs()).spec();
                specs.put(symbol, spec);
                var feed = input == null ? SyntheticTickFeed.defaultDemo(spec, plan.hours())
                        : new Mt5CsvTickFeed(id, input, spec, MarketRuleRegistry.clockConverter(partition.clock()),
                        (int) (plan.gapMs() / 1000L));
                var cfg = EngineConfigLoader.loadYaml(config.resolve("alpharsix-engine-default.yaml"));
                if (cfg.getMarketGapResetSec() * 1000L != plan.gapMs())
                    throw new IllegalArgumentException("Engine marketGapResetSec mismatch with plan gapMs");
                cfg.setDailyRolloverMode(calendarRule.rolloverMode());
                if (frozenSynthetic && cfg.getBar() != null) {
                    // The frozen fixture used an exclusive dwell threshold. Reproduce it only for this
                    // exact SYNTHETIC plan; TRAIN and the live/research engine retain inclusive dwell.
                    var bar = cfg.getBar();
                    bar.setMinDwellBars(bar.getMinDwellBars() <= 1 ? 0 : bar.getMinDwellBars() - 1);
                }
                var engine = new DefaultMultiTimeframeEngine(spec, cfg);
                var indicators = new StreamingIndicatorEngine(spec, IndicatorConfig.defaults(), List.of(), calendarRule.session());
                var sampler = new AlphaSampler(engine, indicators, plan.version(), raw + "|" + specHash, id, plan.maxAgeMs());
                if (input == null) SyntheticTickFeed.generateWarmupBars(spec).forEach(sampler::seed);
                else ResearchWarmupLoader.seedFromTrainPartition(train, symbol, partition, versions, sampler::seed);
                final long startMs = trainStart, endMs = trainEnd;
                try (feed; var quotes = new DataOutputStream(new BufferedOutputStream(
                        Files.newOutputStream(out.resolve(symbol + ".bin"))))) {
                    feed.streamTicks(t -> {
                        if (!Double.isFinite(t.bid()) || !Double.isFinite(t.ask()) || t.bid() <= 0 || t.ask() < t.bid()
                                || (input != null && (t.utcTimestampMs() < startMs || t.utcTimestampMs() >= endMs)))
                            throw new IllegalArgumentException("Invalid training partition " + symbol);
                        try {
                            quotes.writeLong(t.utcTimestampMs());
                            quotes.writeDouble(t.bid());
                            quotes.writeDouble(t.ask());
                        } catch (IOException ex) { throw new UncheckedIOException(ex); }
                        tradingDays.add(Math.floorDiv(t.utcTimestampMs(), 86_400_000L));
                        sampler.onTick(t);
                    });
                }
                DataQualityStats stats = feed instanceof Mt5CsvTickFeed csv ? csv.dataQualityStats()
                        : ((SyntheticTickFeed) feed).dataQualityStats();
                if (input != null && (!hash(input).equals(raw) || stats.forwardFilledSides() != 0
                        || stats.droppedInvalidPriceRows() != 0 || stats.droppedOutOfOrderRows() != 0
                        || stats.validTicksEmitted() == 0 || stats.totalRowsRead() != stats.validTicksEmitted()))
                    throw new IOException("Quarantined " + symbol + " " + stats);
                sources.put(symbol, stats);
                JSON.writeValue(out.resolve(symbol + ".features.json").toFile(), sampler.samples());
            }
        }
        AlphaSettlement.run(plan, specs, out);
        var files = new TreeMap<String, String>();
        try (var stream = Files.list(out)) {
            for (var p : stream.toList()) files.put(p.getFileName().toString(), hash(p));
        }
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("schema", 1);
        manifest.put("plan_file", planKey);
        manifest.put("universe_scope", plan.universeScope());
        manifest.put("plan", plan);
        manifest.put("classification", train == null ? "SYNTHETIC" : "TRAIN");
        if (frozenSynthetic) {
            manifest.put("engine_replay_policy", "FROZEN_ALPHA_001_EXCLUSIVE_BAR_DWELL");
        }
        manifest.put("config", versions);
        manifest.put("specs", specs);
        manifest.put("session", calendarRule.name());
        manifest.put("trading_days", List.copyOf(tradingDays));
        manifest.put("sources", sources);
        manifest.put("files", files);
        JSON.writeValue(out.resolve("manifest.json").toFile(), manifest);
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
}
