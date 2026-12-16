package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.model.InstrumentCatalog;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/** One read-only partition carries exactly one clock, calendar, instrument type and specification revision. */
record ResearchPartition(String venue, String source, long startMs, long endMs, String license,
                         String clock, String calendar, String instrumentType,
                         String rawSha256, String specSha256, String brokerSymbol,
                         Map<String, String> warmupSha256) {
    ResearchPartition {
        MarketRuleRegistry.requireClock(clock);
        MarketRuleRegistry.requireCalendar(calendar);
        MarketRuleRegistry.requireInstrumentType(instrumentType);
        warmupSha256 = Collections.unmodifiableMap(new TreeMap<>(warmupSha256));
    }

    static ResearchPartition training(JsonNode proof, String symbol, String raw, String specHash) {
        long first = proof.path("start_ms").asLong();
        long until = proof.path("end_ms").asLong();
        String clock = proof.path("clock").asText("");
        String calendar = proof.path("calendar").asText("");
        String instrumentType = field(proof, "instrument_type");
        String brokerSymbol = proof.has("broker_symbol") || "CFD".equals(instrumentType)
                ? field(proof, "broker_symbol") : symbol;
        if (!proof.path("sha256").asText().equals(raw) || !"TRAIN".equals(proof.path("split").asText())
                || !"ORIGINAL_BID_ASK".equals(proof.path("kind").asText())
                || !symbol.equals(proof.path("symbol").asText())
                || !specHash.equals(proof.path("spec_sha256").asText())
                || first <= 0 || first >= until || until > proof.path("holdout_start_ms").asLong())
            throw new IllegalArgumentException("Unverified training partition " + symbol);
        MarketRuleRegistry.requireClock(clock);
        MarketRuleRegistry.requireCalendar(calendar);
        MarketRuleRegistry.requireInstrumentType(instrumentType);
        return new ResearchPartition(field(proof, "venue"), field(proof, "source"), first, until,
                field(proof, "license"), clock, calendar, instrumentType, raw, specHash,
                brokerSymbol, warmupDigests(proof.path("warmup_sha256")));
    }

    private static Map<String, String> warmupDigests(JsonNode value) {
        if (value.isMissingNode()) return Map.of(); // Older signed proof means no authenticated warmup.
        if (!value.isObject()) throw new IllegalArgumentException("Invalid provenance warmup_sha256");
        var result = new TreeMap<String, String>();
        value.fields().forEachRemaining(entry -> {
            if (!entry.getKey().matches("H1|H4|D1") || !entry.getValue().isTextual()
                    || !entry.getValue().asText().matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("Invalid warmup SHA-256 declaration");
            }
            result.put(entry.getKey(), entry.getValue().asText());
        });
        return result;
    }

    private static String field(JsonNode proof, String name) {
        JsonNode node = proof.path(name);
        String value = node.asText("");
        if (!node.isTextual() || value.isBlank() || value.length() > 128 || value.contains("|"))
            throw new IllegalArgumentException("Invalid provenance " + name);
        return value;
    }

    InstrumentCatalog.Version bind(InstrumentSpec spec) {
        var key = new InstrumentCatalog.Key(venue, source, spec.symbol(), spec.assetClass().name(), instrumentType);
        return new InstrumentCatalog.Version(key, specSha256, startMs, endMs, spec);
    }
}
