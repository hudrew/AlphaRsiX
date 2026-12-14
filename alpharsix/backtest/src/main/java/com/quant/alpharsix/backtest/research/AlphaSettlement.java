package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.common.model.InstrumentSpec;
import java.io.IOException;
import java.lang.foreign.*;
import java.math.*;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static com.quant.alpharsix.backtest.research.AlphaReplay.*;
import static com.quant.alpharsix.common.enums.Timeframe.M5;
import static java.math.BigDecimal.*;
import static java.math.RoundingMode.HALF_EVEN;

/** Independent replay of frozen decisions. Quotes are 24-byte big-endian tuples in source order. */
final class AlphaSettlement {
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfDouble PRICE = ValueLayout.JAVA_DOUBLE.withOrder(ByteOrder.BIG_ENDIAN);
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000);

    record Quotes(MemorySegment data) {
        static Quotes read(Path file, Arena arena) throws IOException {
            try (var channel = FileChannel.open(file)) {
                if (channel.size() % 24 != 0) throw new IOException("Truncated quote");
                return new Quotes(channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena));
            }
        }
        long size() { return data.byteSize() / 24; }
        long time(long i) { return data.get(LONG, i * 24); }
        double price(long i, boolean ask) { return data.get(PRICE, i * 24 + (ask ? 16 : 8)); }
        long first(long time) {
            long lo = 0, hi = size();
            while (lo < hi) {
                long mid = (lo + hi) >>> 1;
                if (time(mid) < time) lo = mid + 1;
                else hi = mid;
            }
            return lo;
        }
        BigDecimal usd(String currency, long time, long age) {
            if ("USD".equals(currency)) return ONE;
            long i = first(time + 1) - 1;
            if (i < 0 || time - time(i) > age) return null;
            return ONE.divide(valueOf((price(i, true) + price(i, false)) / 2), 18, HALF_EVEN);
        }
        BigDecimal convertToAccount(InstrumentSpec fxSpec, String quoteCurrency, String accountCurrency,
                                    long time, long age) {
            if (accountCurrency.equals(quoteCurrency)) return ONE;
            if (fxSpec == null) return null;
            long i = first(time + 1) - 1;
            if (i < 0 || time - time(i) > age) return null;
            BigDecimal mid = valueOf((price(i, true) + price(i, false)) / 2);
            if (mid.signum() <= 0) return null;
            if (accountCurrency.equals(fxSpec.baseCurrency()) && quoteCurrency.equals(fxSpec.quoteCurrency())) {
                return ONE.divide(mid, 18, HALF_EVEN);
            }
            if (quoteCurrency.equals(fxSpec.baseCurrency()) && accountCurrency.equals(fxSpec.quoteCurrency())) {
                return mid.setScale(18, HALF_EVEN);
            }
            return null;
        }
    }

    record Label(String sample_id, String horizon, String method, String label_version, Long entry_ms,
                 Long exit_ms, Long label_available_ms, Double forward_return, Double mfe_atr,
                 Double mae_atr, String status, String reason_code) {}
    record Ledger(String sample_id, String horizon, String method, String scenario, String cost_version,
                  String account_ccy, String entry_px, String exit_px, String qty, String multiplier,
                  String fx_rate, String entry_fx, String gross, String slippage, String commission,
                  String taxes, String financing, String net, String entry_notional, String net_return,
                  String status, String reason_code) {}

    static Ledger settle(String id, String method, String scenario, int direction, BigDecimal entry,
                         BigDecimal exit, BigDecimal qty, BigDecimal multiplier, BigDecimal fx,
                         BigDecimal entryFx, BigDecimal slipPrice, BigDecimal fee) {
        return settle(id, method, scenario, direction, entry, exit, qty, multiplier, fx, entryFx,
                slipPrice, FeeModel.PER_LOT, fee, "USD");
    }

    static Ledger settle(String id, String method, String scenario, int direction, BigDecimal entry,
                         BigDecimal exit, BigDecimal qty, BigDecimal multiplier, BigDecimal fx,
                         BigDecimal entryFx, BigDecimal slipPrice, FeeModel feeModel,
                         BigDecimal feeRate, String accountCurrency) {
        if (fx == null || entryFx == null || feeModel == null || feeRate == null || slipPrice == null
                || accountCurrency == null || accountCurrency.isBlank()
                || fx.signum() <= 0 || entryFx.signum() <= 0 || qty.signum() <= 0 || multiplier.signum() <= 0
                || feeRate.signum() < 0 || slipPrice.signum() < 0 || Math.abs(direction) != 1)
            throw new IllegalArgumentException("Invalid pricing");
        var units = qty.multiply(multiplier);
        var entryNominalRaw = entry.multiply(units).multiply(entryFx);
        var nominal = entryNominalRaw.setScale(18, HALF_EVEN);
        var gross = exit.subtract(entry).multiply(valueOf(direction)).multiply(units).multiply(fx).setScale(18, HALF_EVEN);
        var slip = slipPrice.multiply(units).multiply(fx.add(entryFx)).setScale(18, HALF_EVEN);
        BigDecimal commission = switch (feeModel) {
            case PER_LOT -> qty.multiply(feeRate).setScale(18, HALF_EVEN);
            case BPS_OF_NOTIONAL -> entryNominalRaw.add(exit.multiply(units).multiply(fx))
                    .multiply(feeRate).divide(TEN_THOUSAND, 18, HALF_EVEN);
        };
        String costVersion = feeModel == FeeModel.PER_LOT ? "linear-v1" : "linear-bps-v1";
        var net = gross.subtract(slip).subtract(commission).setScale(2, HALF_EVEN);
        return new Ledger(id, "M5x3", method, scenario, costVersion, accountCurrency, entry.toPlainString(),
                exit.toPlainString(), qty.toPlainString(), multiplier.toPlainString(), fx.toPlainString(),
                entryFx.toPlainString(), gross.toPlainString(), slip.toPlainString(), commission.toPlainString(),
                "0", "0", net.toPlainString(), nominal.toPlainString(), net.divide(nominal, 18, HALF_EVEN).toPlainString(), "OK", "");
    }

    static boolean supportsPair(InstrumentSpec fxSpec, String quoteCurrency, String accountCurrency) {
        if (fxSpec == null) return false;
        return (accountCurrency.equals(fxSpec.baseCurrency()) && quoteCurrency.equals(fxSpec.quoteCurrency()))
                || (quoteCurrency.equals(fxSpec.baseCurrency()) && accountCurrency.equals(fxSpec.quoteCurrency()));
    }

    static void run(Plan p, Map<String, InstrumentSpec> specs, Path root) throws IOException {
        List<Label> labels = new ArrayList<>();
        List<Ledger> ledger = new ArrayList<>();
        Map<String, Quotes> fxCache = new HashMap<>();
        try (var arena = Arena.ofConfined()) {
            for (var spec : specs.values()) {
                Quotes fx = null;
                InstrumentSpec fxSpec = null;
                if (!p.accountCurrency().equals(spec.quoteCurrency())) {
                    String fxSym = p.resolveFxSymbol(spec.quoteCurrency());
                    if (fxSym == null || fxSym.isBlank()) {
                        throw new IllegalArgumentException("MISSING_FX: no FX pair configured for "
                                + spec.symbol() + " (" + spec.quoteCurrency() + "->" + p.accountCurrency() + ")");
                    }
                    fxSpec = specs.get(fxSym);
                    if (!supportsPair(fxSpec, spec.quoteCurrency(), p.accountCurrency())) {
                        throw new IllegalArgumentException("MISSING_FX: invalid or missing FX spec "
                                + fxSym + " for " + spec.quoteCurrency() + "->" + p.accountCurrency());
                    }
                    Path fxFile = root.resolve(fxSym + ".bin");
                    if (!Files.isRegularFile(fxFile)) {
                        throw new IllegalArgumentException("MISSING_FX: missing FX quote file " + fxFile.getFileName());
                    }
                    fx = fxCache.get(fxSym);
                    if (fx == null) {
                        fx = Quotes.read(fxFile, arena);
                        fxCache.put(fxSym, fx);
                    }
                }
                var quotes = Quotes.read(root.resolve(spec.symbol() + ".bin"), arena);
                var samples = JSON.readValue(root.resolve(spec.symbol() + ".features.json").toFile(), AlphaSampler.Sample[].class);
                for (var s : samples) {
                    for (String method : List.of("FIXED", "BARRIER")) {
                        String reason = evaluate(p, spec, quotes, fx, fxSpec, s, method, labels, ledger);
                        if (!reason.isEmpty()) labels.add(new Label(s.sample_id(), "M5x3", method, "v1",
                                null, null, null, null, null, null, "EXCLUDED", reason));
                    }
                }
            }
        }
        JSON.writeValue(root.resolve("labels.json").toFile(), labels);
        JSON.writeValue(root.resolve("ledger.json").toFile(), ledger);
    }

    private static String evaluate(Plan p, InstrumentSpec spec, Quotes q, Quotes fx, InstrumentSpec fxSpec,
                                   AlphaSampler.Sample s, String method, List<Label> labels, List<Ledger> ledger) {
        if (!s.reason_code().isEmpty()) return s.reason_code();
        long start = s.signal_available_ms() + p.delayMs();
        long end = s.bar_close_ms() + 3 * M5.durationMs();
        long a = Math.max(s.decision_seq(), q.first(start));
        if (a >= q.size() || q.time(a) - start > p.maxAgeMs() || q.time(a) >= end) return "MISSING_ENTRY";
        int dir = s.direction();
        double entry = q.price(a, dir > 0);
        double mfe = 0, mae = 0;
        long i = a;
        for (; i < q.size(); ++i) {
            if (i > a && q.time(i) - q.time(i - 1) > p.gapMs()) return "GAP";
            if (q.time(i) > end + p.maxAgeMs()) return "MISSING_EXIT";
            double move = dir * (q.price(i, dir < 0) - entry) / s.atr();
            mfe = Math.max(mfe, move);
            mae = Math.min(mae, move);
            if (q.time(i) >= end || ("BARRIER".equals(method) && Math.abs(move) >= p.barrierAtr())) break;
        }
        if (i >= q.size()) return "INCOMPLETE";
        double exit = q.price(i, dir < 0);
        BigDecimal f0, f1;
        if (p.accountCurrency().equals(spec.quoteCurrency())) {
            f0 = ONE;
            f1 = ONE;
        } else {
            if (fx == null || fxSpec == null) return "MISSING_FX";
            f0 = fx.convertToAccount(fxSpec, spec.quoteCurrency(), p.accountCurrency(), q.time(a), p.maxAgeMs());
            f1 = fx.convertToAccount(fxSpec, spec.quoteCurrency(), p.accountCurrency(), q.time(i), p.maxAgeMs());
            if (f0 == null || f1 == null) return "MISSING_FX";
        }
        labels.add(new Label(s.sample_id(), "M5x3", method, "v1", q.time(a), q.time(i), q.time(i),
                dir * (exit - entry) / entry, mfe, mae, "OK", ""));
        FeeModel feeModel = p.resolvedFeeModel();
        BigDecimal feeRate = feeModel == FeeModel.PER_LOT ? valueOf(spec.commissionPerLotUsd()) : p.feeBps();
        for (String scenario : List.of("ZERO", "NORMAL", "STRESS")) {
            double slip = switch (scenario) {
                case "NORMAL" -> spec.defaultSlippageNormalPips();
                case "STRESS" -> spec.defaultSlippageStressPips();
                default -> 0;
            };
            ledger.add(settle(s.sample_id(), method, scenario, dir, valueOf(entry), valueOf(exit),
                    p.quantity(), valueOf(spec.contractSize()), f1, f0, valueOf(slip).multiply(valueOf(spec.pipSize())),
                    feeModel, feeRate, p.accountCurrency()));
        }
        return "";
    }
}
