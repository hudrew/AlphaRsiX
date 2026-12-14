package com.quant.alpharsix.backtest.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.model.InstrumentCatalog;
import com.quant.alpharsix.common.model.InstrumentSpec;

/** One read-only partition carries exactly one clock, calendar, instrument type and specification revision. */
record ResearchPartition(String venue, String source, long startMs, long endMs, String license,
                         String clock, String calendar, String instrumentType,
                         String rawSha256, String specSha256) {
    ResearchPartition {
        MarketRuleRegistry.requireClock(clock);
        MarketRuleRegistry.requireCalendar(calendar);
        MarketRuleRegistry.requireInstrumentType(instrumentType);
    }

    static ResearchPartition training(JsonNode proof, String symbol, String raw, String specHash) {
        long first = proof.path("start_ms").asLong();
        long until = proof.path("end_ms").asLong();
        String clock = proof.path("clock").asText("");
        String calendar = proof.path("calendar").asText("");
        String instrumentType = proof.has("instrument_type") && !proof.get("instrument_type").isNull()
                ? proof.path("instrument_type").asText("")
                : "SPOT";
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
                field(proof, "license"), clock, calendar, instrumentType, raw, specHash);
    }

    private static String field(JsonNode proof, String name) {
        String value = proof.path(name).asText("");
        if (value.isBlank() || value.length() > 128 || value.contains("|"))
            throw new IllegalArgumentException("Invalid provenance " + name);
        return value;
    }

    InstrumentCatalog.Version bind(InstrumentSpec spec) {
        var key = new InstrumentCatalog.Key(venue, source, spec.symbol(), spec.assetClass().name(), instrumentType);
        return new InstrumentCatalog.Version(key, specSha256, startMs, endMs, spec);
    }
}
