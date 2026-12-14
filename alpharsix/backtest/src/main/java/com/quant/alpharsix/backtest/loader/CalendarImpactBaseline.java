package com.quant.alpharsix.backtest.loader;

import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.model.InstrumentSpec;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Lightweight, zero-maintenance historical volatility & whipsaw baseline reference
 * for major macro calendar events (NFP / CPI / FOMC / Core PCE / GDP / PMI / Jobless Claims).
 * Scales automatically by InstrumentSpec.assetClass so it remains multi-instrument generic.
 */
public final class CalendarImpactBaseline {
    private CalendarImpactBaseline() {}

    public static Map<String, Object> forEvent(EconomicCalendarService.CalendarItem event, InstrumentSpec spec) {
        if (event == null) {
            return Map.of();
        }
        String name = (event.eventName() == null ? "" : event.eventName()).toUpperCase(Locale.ROOT);
        String cat = (event.category() == null ? "" : event.category()).toUpperCase(Locale.ROOT);

        // Baseline gold (XAUUSD) typical 15m / 1h amplitudes in pips (1 pip = 0.1 USD for XAUUSD -> 150 pips = $15)
        String profileName;
        int avg15mPips;
        int avg1hPips;
        int whipsawProbPct;
        String tacticalNote;

        if (name.contains("NON-FARM") || name.contains("NONFARM") || name.contains("NFP") || name.contains("非农")) {
            profileName = "美国非农就业 (NFP)";
            avg15mPips = 160;
            avg1hPips = 260;
            whipsawProbPct = 68;
            tacticalNote = "极易出现首 1~3 分钟双向扫损（薪资增速与失业率分项互相打架），建议等 M5 收盘后再确认主方向。";
        } else if (name.contains("CPI") || name.contains("通胀") || name.contains("消费者物价")) {
            profileName = "通胀指标 (CPI)";
            avg15mPips = 150;
            avg1hPips = 240;
            whipsawProbPct = 58;
            tacticalNote = "核心 CPI 环比权重往往大于整体 CPI；若偏离预期 >= 0.1%，首波单边延续率较高。";
        } else if (name.contains("FOMC") || name.contains("FED") || name.contains("RATE DECISION") || name.contains("利率决议") || name.contains("POWELL") || name.contains("鲍威尔")) {
            profileName = "央行利率决议 / 发布会";
            avg15mPips = 180;
            avg1hPips = 320;
            whipsawProbPct = 74;
            tacticalNote = "决议声明与 30 分钟后的新闻发布会常走出截然相反的两波行情，发布会前切忌重仓押单边。";
        } else if (name.contains("PCE")) {
            profileName = "核心 PCE 物价指数";
            avg15mPips = 95;
            avg1hPips = 160;
            whipsawProbPct = 52;
            tacticalNote = "美联储最偏爱的通胀口径，因 CPI/PPI 已先行公布，通常仅在意外偏离预期时引发大幅单边。";
        } else if (name.contains("GDP") || name.contains("RETAIL") || name.contains("零售")) {
            profileName = "增长 / 消费数据 (GDP / Retail)";
            avg15mPips = 85;
            avg1hPips = 145;
            whipsawProbPct = 48;
            tacticalNote = "若与当前 H1 主结构同向共振，往往形成干净的日内波段推进。";
        } else if (name.contains("PMI") || name.contains("ISM") || name.contains("UNEMPLOYMENT") || name.contains("CLAIMS") || name.contains("初请")) {
            profileName = "高频景气/就业指标 (PMI / 初请)";
            avg15mPips = 70;
            avg1hPips = 120;
            whipsawProbPct = 45;
            tacticalNote = "单次冲击持续时间多为 15~45 分钟，关注关键支撑/阻力共振带处是否出现资金炸弹吸收。";
        } else if ("HIGH".equalsIgnoreCase(event.importance()) || "CENTRAL_BANK".equals(cat)) {
            profileName = "高重要度宏观事件";
            avg15mPips = 90;
            avg1hPips = 155;
            whipsawProbPct = 55;
            tacticalNote = "高关注宏观催化，遵守黑窗前后 HALT 保护，待点差恢复常态后评估突破有效性。";
        } else {
            profileName = "常规宏观数据";
            avg15mPips = 40;
            avg1hPips = 75;
            whipsawProbPct = 35;
            tacticalNote = "通常难以扭转 H1/H4 既有结构，主要表现为局部测试 VWAP/POC 后的顺势延续。";
        }

        // Scale to target instrument class (XAUUSD = 1.0x, FX majors ~0.35x pips, JPY crosses ~0.55x pips)
        double scale = 1.0;
        String unit = "pips";
        if (spec != null) {
            if (spec.assetClass() == AssetClass.METAL) {
                scale = "XAGUSD".equalsIgnoreCase(spec.symbol()) ? 0.35 : 1.0;
            } else if ("JPY".equalsIgnoreCase(spec.quoteCurrency())) {
                scale = 0.55;
            } else {
                scale = 0.35;
            }
        }
        int scaled15m = Math.max(8, (int) Math.round(avg15mPips * scale));
        int scaled1h = Math.max(15, (int) Math.round(avg1hPips * scale));

        String priceDelta15m = spec != null
                ? String.format(Locale.US, "%.2f", scaled15m * spec.pipSize())
                : String.valueOf(scaled15m);
        String priceDelta1h = spec != null
                ? String.format(Locale.US, "%.2f", scaled1h * spec.pipSize())
                : String.valueOf(scaled1h);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("profileName", profileName);
        out.put("avg15mPips", scaled15m);
        out.put("avg1hPips", scaled1h);
        out.put("avg15mPriceMove", priceDelta15m);
        out.put("avg1hPriceMove", priceDelta1h);
        out.put("unit", unit);
        out.put("whipsawProbPct", whipsawProbPct);
        out.put("tacticalNote", tacticalNote);
        out.put("surpriseNumericDiff", computeSurpriseNumericDiff(event.actual(), event.forecast()));
        return out;
    }

    private static String computeSurpriseNumericDiff(String actual, String forecast) {
        Double a = parseFirstNumber(actual);
        Double f = parseFirstNumber(forecast);
        if (a == null || f == null) {
            return "";
        }
        double diff = a - f;
        String suffix = (actual != null && actual.contains("%")) ? "%" : (actual != null && actual.toUpperCase(Locale.ROOT).contains("K") ? "K" : "");
        return String.format(Locale.US, "%+.2f%s", diff, suffix);
    }

    private static Double parseFirstNumber(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[-+]?\\d+(?:\\.\\d+)?").matcher(text.replace(",", ""));
        if (!m.find()) {
            return null;
        }
        try {
            return Double.parseDouble(m.group());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
