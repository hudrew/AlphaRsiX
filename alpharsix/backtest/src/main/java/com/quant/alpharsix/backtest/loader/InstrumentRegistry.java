package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Loads InstrumentSpec definitions from config/instruments.yaml.
 */
public final class InstrumentRegistry {
    private final Map<String, InstrumentSpec> specs = new LinkedHashMap<>();

    public InstrumentRegistry(List<InstrumentSpec> list) {
        for (InstrumentSpec s : list) {
            specs.put(s.symbol().toUpperCase(Locale.ROOT), s);
        }
    }

    public static InstrumentRegistry loadYaml(Path yamlPath) throws IOException {
        InstrumentsFile file = JsonYamlMappers.yaml().readValue(yamlPath.toFile(), InstrumentsFile.class);
        return new InstrumentRegistry(file.instruments());
    }

    /** Parse the same bounded YAML bytes that the caller hashed for provenance. */
    public static InstrumentRegistry loadYaml(byte[] yamlBytes) throws IOException {
        InstrumentsFile file = JsonYamlMappers.yaml().readValue(yamlBytes, InstrumentsFile.class);
        return new InstrumentRegistry(file.instruments());
    }

    public static InstrumentRegistry builtInDefaults() {
        return new InstrumentRegistry(List.of(
                new InstrumentSpec("XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL, "XAU", "USD", List.of("USD"), 0.10, 100.0, 1.0, 7.0, 8.0, 3.0, 6.0),
                new InstrumentSpec("XAGUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL, "XAG", "USD", List.of("USD"), 0.01, 5000.0, 1.0, 7.0, 6.0, 2.0, 4.0),
                new InstrumentSpec("EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR, "EUR", "USD", List.of("EUR", "USD"), 0.0001, 100000.0, 1.0, 7.0, 2.5, 0.3, 0.6),
                new InstrumentSpec("GBPUSD", AssetClass.FX_MAJOR, InstrumentProfile.HIGH_BETA_CROSS, "GBP", "USD", List.of("GBP", "USD"), 0.0001, 100000.0, 1.0, 7.0, 3.5, 0.5, 1.0),
                new InstrumentSpec("USDJPY", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR, "USD", "JPY", List.of("USD", "JPY"), 0.01, 100000.0, 0.0067, 7.0, 3.0, 0.4, 0.8),
                new InstrumentSpec("AUDUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR, "AUD", "USD", List.of("AUD", "USD"), 0.0001, 100000.0, 1.0, 7.0, 3.0, 0.4, 0.8),
                new InstrumentSpec("USDCAD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR, "USD", "CAD", List.of("USD", "CAD"), 0.0001, 100000.0, 0.73, 7.0, 3.5, 0.5, 1.0),
                new InstrumentSpec("USDCHF", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR, "USD", "CHF", List.of("USD", "CHF"), 0.0001, 100000.0, 1.13, 7.0, 3.5, 0.5, 1.0),
                new InstrumentSpec("NZDUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR, "NZD", "USD", List.of("NZD", "USD"), 0.0001, 100000.0, 1.0, 7.0, 3.5, 0.5, 1.0),
                new InstrumentSpec("EURJPY", AssetClass.FX_CROSS, InstrumentProfile.HIGH_BETA_CROSS, "EUR", "JPY", List.of("EUR", "JPY"), 0.01, 100000.0, 0.0067, 7.0, 4.0, 0.6, 1.2),
                new InstrumentSpec("GBPJPY", AssetClass.FX_CROSS, InstrumentProfile.HIGH_BETA_CROSS, "GBP", "JPY", List.of("GBP", "JPY"), 0.01, 100000.0, 0.0067, 7.0, 4.5, 0.8, 1.6),
                new InstrumentSpec("EURGBP", AssetClass.FX_CROSS, InstrumentProfile.MEAN_REVERTING_CROSS, "EUR", "GBP", List.of("EUR", "GBP"), 0.0001, 100000.0, 1.27, 7.0, 3.0, 0.4, 0.8)
        ));
    }

    public InstrumentSpec require(String symbol) {
        InstrumentSpec spec = specs.get(symbol.toUpperCase(Locale.ROOT));
        if (spec == null) {
            throw new IllegalArgumentException("Unknown instrument symbol: " + symbol + ". Add it to config/instruments.yaml");
        }
        return spec;
    }

    public InstrumentSpec find(String symbol) {
        return specs.get(symbol.toUpperCase(Locale.ROOT));
    }

    public Collection<InstrumentSpec> all() {
        return Collections.unmodifiableCollection(specs.values());
    }

    private record InstrumentsFile(List<InstrumentSpec> instruments) {}
}
