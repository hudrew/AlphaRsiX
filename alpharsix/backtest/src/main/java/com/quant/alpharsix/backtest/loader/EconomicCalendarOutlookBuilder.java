package com.quant.alpharsix.backtest.loader;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import com.quant.alpharsix.backtest.metrics.DirectionalForecastSynthesizer;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.model.InstrumentSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Strictly causal Indicator x Calendar pre-event & post-event outlook builder extracted from
 * {@link EconomicCalendarService} (Architecture Refactoring Plan P2-2).
 *
 * <p>Reuses {@link DirectionalForecastSynthesizer}, {@link CalendarRules}, and {@link CalendarImpactBaseline}
 * directly without introducing parallel forecast or impact models.</p>
 */
final class EconomicCalendarOutlookBuilder {

    private static final Logger log = LoggerFactory.getLogger(EconomicCalendarOutlookBuilder.class);
    private static final ObjectMapper MAPPER = JsonYamlMappers.json();

    private EconomicCalendarOutlookBuilder() {}

    static Map<String, Object> buildIndicatorLinkageOutlook(
            String rawSymbol,
            String requestedEventId,
            Path dashboardDataDir,
            Path calendarCsvPath,
            List<EconomicCalendarService.CalendarItem> allEvents,
            InstrumentRegistry registry,
            long nowUtcMs,
            MacroFactorService macroService,
            CalendarRules rules,
            CalendarImpactBaseline impactBaseline,
            int blackoutBeforeSec,
            int blackoutAfterSec
    ) {
        String symbol = (rawSymbol == null || rawSymbol.isBlank()) ? "" : rawSymbol.trim().toUpperCase(Locale.ROOT);
        InstrumentSpec spec = symbol.isEmpty() ? null : registry.find(symbol);
        if (spec == null) {
            spec = registry.find("XAUUSD");
            if (spec == null) {
                spec = registry.all().stream().findFirst()
                        .orElseThrow(() -> new IllegalStateException("InstrumentRegistry is empty"));
            }
            symbol = spec.symbol();
        }

        final String targetSym = symbol;
        List<EconomicCalendarService.CalendarItem> symEvents = allEvents.stream()
                .filter(e -> e.affectedSymbols().contains(targetSym))
                .toList();

        // Pick target event: requestedEventId > nearest upcoming HIGH event > nearest upcoming any event > latest past HIGH event
        EconomicCalendarService.CalendarItem targetEvent = null;
        if (requestedEventId != null && !requestedEventId.isBlank()) {
            targetEvent = allEvents.stream().filter(e -> e.eventId().equals(requestedEventId.trim())).findFirst().orElse(null);
        }
        if (targetEvent == null) {
            targetEvent = symEvents.stream()
                    .filter(e -> e.eventUtcMs() >= nowUtcMs - 3600_000L && "HIGH".equalsIgnoreCase(e.importance()))
                    .findFirst()
                    .orElse(null);
        }
        if (targetEvent == null) {
            targetEvent = symEvents.stream()
                    .filter(e -> e.eventUtcMs() >= nowUtcMs - 3600_000L)
                    .findFirst()
                    .orElse(symEvents.isEmpty() ? null : symEvents.get(symEvents.size() - 1));
        }

        // Load active indicators_radar.json and matrix_snapshots.json (strictly current state, zero future data)
        Map<String, Map<String, Object>> symRadar = loadSymbolRadar(dashboardDataDir, symbol);
        Map<String, Object> latestMatrixSnap = loadSymbolLatestMatrix(dashboardDataDir, symbol);

        // Score multi-timeframe technical posture
        Map<String, Integer> tfWeights = Map.of(
                "D1", 20, "H4", 22, "H1", 20, "M30", 12, "M15", 10, "M10", 6, "M5", 5, "MICRO", 5
        );
        double weightedScore = 0.0;
        double weightSum = 0.0;
        List<String> squeezeTfs = new ArrayList<>();
        List<String> overboughtTfs = new ArrayList<>();
        List<String> oversoldTfs = new ArrayList<>();
        List<Map<String, Object>> tfBreakdown = new ArrayList<>();

        for (String tf : List.of("D1", "H4", "H1", "M30", "M15", "M10", "M5", "MICRO")) {
            Map<String, Object> cell = symRadar.get(tf);
            if (cell == null) continue;
            int w = tfWeights.getOrDefault(tf, 5);
            String emaAlign = String.valueOf(cell.getOrDefault("emaAlignment", "MIXED"));
            double macdHist = toDouble(cell.get("macdHist"), 0.0);
            double rsi = toDouble(cell.get("rsi14"), 50.0);
            boolean sqz = Boolean.TRUE.equals(cell.get("bollSqueeze"));
            String alpharsix = String.valueOf(cell.getOrDefault("alpharsix", "NORMAL_MOMENTUM"));
            String dir = String.valueOf(cell.getOrDefault("dir", "NEUTRAL"));

            double tfScore = 0.0;
            if ("BULL_ALIGNED".equals(emaAlign)) tfScore += 45.0;
            else if ("BEAR_ALIGNED".equals(emaAlign)) tfScore -= 45.0;
            if (macdHist > 0) tfScore += 20.0;
            else if (macdHist < 0) tfScore -= 20.0;
            if ("BULLISH".equals(dir)) tfScore += 25.0;
            else if ("BEARISH".equals(dir)) tfScore -= 25.0;
            if (rsi > 55 && rsi < 75) tfScore += 10.0;
            else if (rsi < 45 && rsi > 25) tfScore -= 10.0;

            weightedScore += tfScore * w;
            weightSum += w;

            if (sqz) squeezeTfs.add("MICRO".equals(tf) ? "M1" : tf);
            if (rsi >= 70.0) overboughtTfs.add("MICRO".equals(tf) ? "M1" : tf);
            if (rsi <= 30.0) oversoldTfs.add("MICRO".equals(tf) ? "M1" : tf);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("timeframe", tf);
            row.put("close", toDouble(cell.get("close"), 0.0));
            row.put("emaAlignment", emaAlign);
            row.put("macdHist", macdHist);
            row.put("rsi14", rsi);
            row.put("kdjJ", toDouble(cell.get("kdjJ"), 50.0));
            row.put("bollSqueeze", sqz);
            row.put("bollWidthPct", toDouble(cell.get("bollWidthPct"), 0.0));
            row.put("pocPrice", toDouble(cell.get("pocPrice"), 0.0));
            row.put("vahPrice", toDouble(cell.get("vahPrice"), 0.0));
            row.put("valPrice", toDouble(cell.get("valPrice"), 0.0));
            row.put("vwap", toDouble(cell.get("vwap"), 0.0));
            row.put("alpharsix", alpharsix);
            row.put("dir", dir);
            tfBreakdown.add(row);
        }

        int techScore = weightSum > 0 ? (int) Math.round(weightedScore / weightSum) : 0;
        String techBias = techScore >= 25 ? "BULLISH" : (techScore <= -25 ? "BEARISH" : "NEUTRAL");
        var synthesis = DirectionalForecastSynthesizer.fromDashboardContext(
                dashboardDataDir, symbol, nowUtcMs, macroService,
                macroService == null ? Map.of() : macroService.peekCachedContext(),
                Files.exists(calendarCsvPath) ? allEvents : null);
        // Legacy unversioned fixtures keep their display fields; a versioned publication uses shared synthesis.
        if (synthesis.asOfUtcMs() > 0 || Files.isRegularFile(dashboardDataDir.resolve("manifest.json"))) {
            techScore = (int) Math.round(synthesis.score());
            techBias = synthesis.bias();
        }
        String techBiasLabel;
        if (techScore >= 40) techBiasLabel = overboughtTfs.size() >= 2 ? "多头强势（高位超买防利好兑现回撤）" : "多头多周期顺势共振";
        else if (techScore >= 18) techBiasLabel = "温和偏多结构";
        else if (techScore <= -40) techBiasLabel = oversoldTfs.size() >= 2 ? "空头强势（低位超卖防利空出尽反抽）" : "空头多周期顺势共振";
        else if (techScore <= -18) techBiasLabel = "温和偏空结构";
        else techBiasLabel = squeezeTfs.isEmpty() ? "多空分歧震荡区间" : "低波收口蓄势（变盘临界）";

        // Key reference price levels from H1 (primary intraday structure) falling back to M15 / MICRO
        Map<String, Object> refCell = symRadar.getOrDefault("H1", symRadar.getOrDefault("M15", symRadar.get("MICRO")));
        Map<String, Object> microCell = symRadar.getOrDefault("MICRO", refCell);
        double livePrice = microCell != null ? toDouble(microCell.get("close"), 0.0) : 0.0;
        double poc = refCell != null ? toDouble(refCell.get("pocPrice"), 0.0) : 0.0;
        double vah = refCell != null ? toDouble(refCell.get("vahPrice"), 0.0) : 0.0;
        double val = refCell != null ? toDouble(refCell.get("valPrice"), 0.0) : 0.0;
        double vwap = refCell != null ? toDouble(refCell.get("vwap"), 0.0) : 0.0;
        double bollUp = refCell != null ? toDouble(refCell.get("bollUpper"), 0.0) : 0.0;
        double bollLow = refCell != null ? toDouble(refCell.get("bollLower"), 0.0) : 0.0;

        int overallAlign = latestMatrixSnap != null ? (int) toDouble(latestMatrixSnap.get("overallAlignmentScore"), 0) : 0;
        int macroAlign = latestMatrixSnap != null ? (int) toDouble(latestMatrixSnap.get("macroAlignmentScore"), 0) : 0;
        int intradayAlign = latestMatrixSnap != null ? (int) toDouble(latestMatrixSnap.get("intradayAlignmentScore"), 0) : 0;
        boolean haltActive = latestMatrixSnap != null && Boolean.TRUE.equals(latestMatrixSnap.get("executionHaltActive"));

        Map<String, Object> keyLevels = new LinkedHashMap<>();
        keyLevels.put("livePrice", livePrice);
        keyLevels.put("vahResistance", vah);
        keyLevels.put("pocPivot", poc);
        keyLevels.put("valSupport", val);
        keyLevels.put("vwap", vwap);
        keyLevels.put("bollUpper", bollUp);
        keyLevels.put("bollLower", bollLow);
        keyLevels.put("priceVsPocPct", (poc > 0 && livePrice > 0) ? Math.round(((livePrice - poc) / poc) * 10000.0) / 100.0 : 0.0);

        boolean template = targetEvent != null && "TEMPLATE".equals(targetEvent.source());
        List<Map<String, Object>> scenarios = template ? List.of() : buildScenarios(
                spec, targetEvent, techScore, techBias, squeezeTfs, overboughtTfs, oversoldTfs,
                livePrice, poc, vah, val, blackoutBeforeSec, blackoutAfterSec);

        Map<String, Object> postEventVerdict = buildPostEventVerdict(spec, targetEvent, techBias, nowUtcMs, rules);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("symbol", symbol);
        result.put("forecastSynthesis", synthesis);
        result.put("generatedAtUtcMs", nowUtcMs);
        result.put("hasLiveIndicatorData", !tfBreakdown.isEmpty());
        result.put("targetEvent", targetEvent);
        result.put("eventPhase", template ? "TEMPLATE" : targetEvent != null ? computeEventPhase(targetEvent, nowUtcMs) : "NONE");
        result.put("countdownSec", !template && targetEvent != null ? (targetEvent.eventUtcMs() - nowUtcMs) / 1000L : null);
        LocalDate tokyoToday = Instant.ofEpochMilli(nowUtcMs).atZone(ZoneId.of("Asia/Tokyo")).toLocalDate();
        result.put("meetingsWithoutReleaseTime", spec.affectedNewsCurrencies().contains("JPY")
                ? rules.untimedMeetings().stream()
                    .filter(m -> !m.date().isBefore(tokyoToday) && !m.date().isAfter(tokyoToday.plusDays(62)))
                    .map(m -> Map.of("bank", m.bank(), "localDate", m.date().toString(), "zone", "Asia/Tokyo"))
                    .toList()
                : List.of());
        result.put("technicalBiasScore", techScore);
        result.put("technicalBias", techBias);
        result.put("technicalBiasLabel", techBiasLabel);
        result.put("overallAlignmentScore", overallAlign);
        result.put("macroAlignmentScore", macroAlign);
        result.put("intradayAlignmentScore", intradayAlign);
        result.put("executionHaltActive", haltActive || "HALT".equals(synthesis.status()));
        result.put("squeezeTimeframes", squeezeTfs);
        result.put("overboughtTimeframes", overboughtTfs);
        result.put("oversoldTimeframes", oversoldTfs);
        result.put("keyLevels", keyLevels);
        result.put("timeframeBreakdown", tfBreakdown);
        result.put("scenarios", scenarios);
        result.put("postEventVerdict", postEventVerdict);
        result.put("historicalImpact", impactBaseline.lookup(targetEvent, spec, nowUtcMs));
        return result;
    }

    private static List<Map<String, Object>> buildScenarios(
            InstrumentSpec spec,
            EconomicCalendarService.CalendarItem ev,
            int techScore,
            String techBias,
            List<String> squeezeTfs,
            List<String> overboughtTfs,
            List<String> oversoldTfs,
            double livePrice,
            double poc,
            double vah,
            double val,
            int blackoutBeforeSec,
            int blackoutAfterSec
    ) {
        String symbol = spec.symbol();
        String assetLabel = spec.assetClass() == AssetClass.METAL ? "贵金属 (" + symbol + ")" : symbol;
        double pipSize = spec.pipSize();
        int decimals = pipSize >= 0.05 ? 2 : (pipSize >= 0.005 ? 3 : 5);
        String evName = ev != null ? ev.eventName() : "即将公布的核心宏观数据";
        String bullTrigger = scenarioTrigger(spec, ev, MarketDirection.BULLISH);
        String bearTrigger = scenarioTrigger(spec, ev, MarketDirection.BEARISH);

        // Scenario 1: Bullish catalyst
        String bullTag;
        String bullAction;
        if ("BULLISH".equals(techBias) && overboughtTfs.size() >= 2) {
            bullTag = "高位利好防冲高回落";
            bullAction = String.format(Locale.ROOT,
                    "当前 %s 偏多但 %s 已超买；若「%s」触发利多，警惕脉冲突破 VAH(%s) 后获利回吐，避免第一时间追高，等待黑窗结束回踩确认。",
                    assetLabel, String.join("/", overboughtTfs), evName, fmtPrice(vah, decimals));
        } else if ("BULLISH".equals(techBias) || !squeezeTfs.isEmpty()) {
            bullTag = "顺势共振加速看涨";
            bullAction = String.format(Locale.ROOT,
                    "技术面评分 %+d%s；若数据利多，极易引发向上单边爆发，重点观察站稳 POC(%s) 并突破 VAH(%s) 后的延续趋势。",
                    techScore, squeezeTfs.isEmpty() ? "" : " 且 " + String.join("/", squeezeTfs) + " 布林带收口蓄势",
                    fmtPrice(poc, decimals), fmtPrice(vah, decimals));
        } else if ("BEARISH".equals(techBias) && oversoldTfs.size() >= 2) {
            bullTag = "超卖空头回补急拉";
            bullAction = String.format(Locale.ROOT,
                    "当前 %s 处于超卖区 (%s)；一旦数据利多极易触发空头回补 V 型反抽，首目标回归 H1 POC(%s)，次目标 VAH(%s)。",
                    assetLabel, String.join("/", oversoldTfs), fmtPrice(poc, decimals), fmtPrice(vah, decimals));
        } else {
            bullTag = "逆势反弹测试阻力";
            bullAction = String.format(Locale.ROOT,
                    "当前中大周期仍偏弱 (%+d)，数据利多更可能先表现为向 POC(%s) 的修复反弹，需观察 H1 是否重新翻为多头排列。",
                    techScore, fmtPrice(poc, decimals));
        }

        // Scenario 2: Bearish catalyst
        String bearTag;
        String bearAction;
        if ("BEARISH".equals(techBias) && oversoldTfs.size() >= 2) {
            bearTag = "低位利空防卖事实反抽";
            bearAction = String.format(Locale.ROOT,
                    "当前 %s 已在 %s 深度超卖；若数据利空先下探 VAL(%s)，需高度警惕下影线扫损后“利空出尽”反抽，切忌低位盲目追空。",
                    assetLabel, String.join("/", oversoldTfs), fmtPrice(val, decimals));
        } else if ("BEARISH".equals(techBias) || !squeezeTfs.isEmpty()) {
            bearTag = "顺势破位加速下探";
            bearAction = String.format(Locale.ROOT,
                    "技术面评分 %+d%s；若数据利空，空头动能将与基本面共振，跌破 VAL(%s) 后下方空间打开，注意跟踪 H1/H4 趋势延续。",
                    techScore, squeezeTfs.isEmpty() ? "" : " 且 " + String.join("/", squeezeTfs) + " 收口蓄势",
                    fmtPrice(val, decimals));
        } else if ("BULLISH".equals(techBias) && overboughtTfs.size() >= 2) {
            bearTag = "高位买预期卖事实杀跌";
            bearAction = String.format(Locale.ROOT,
                    "事件前 %s 已拉升超买 (%s)，若数据利空将触发多头踩踏回调，首看回撤 POC(%s)，失守则下看 VAL(%s)。",
                    assetLabel, String.join("/", overboughtTfs), fmtPrice(poc, decimals), fmtPrice(val, decimals));
        } else {
            bearTag = "高位承压回踩支撑";
            bearAction = String.format(Locale.ROOT,
                    "数据利空将压制短线多头，重点检验 VAL(%s) 与现价(%s) 下方筹码承接力，跌破则结构转空。",
                    fmtPrice(val, decimals), fmtPrice(livePrice, decimals));
        }

        // Scenario 3: In-line / Whipsaw Blackout Guard
        int beforeMin = ev != null ? (int) ((ev.eventUtcMs() - ev.blackoutStartUtcMs()) / 60_000L) : blackoutBeforeSec / 60;
        int afterMin = ev != null ? (int) ((ev.blackoutEndUtcMs() - ev.eventUtcMs()) / 60_000L) : blackoutAfterSec / 60;
        String chopAction = String.format(Locale.ROOT,
                "事件前后 [-%d 分钟, +%d 分钟] 引擎将自动触发 HALT 硬风控保护并静默技术指标误报警；若实值接近预期，大概率演化为上下扫损的 HIGH_VOL_CHOP 洗盘，建议等待 M5/M15 收盘确认方向后再跟随。",
                beforeMin, afterMin);

        List<Map<String, Object>> list = new ArrayList<>();
        list.add(Map.of(
                "key", "BULLISH_CATALYST",
                "title", "情景 A · 利多" + symbol,
                "trigger", bullTrigger,
                "verdictTag", bullTag,
                "tone", "bull",
                "analysis", bullAction
        ));
        list.add(Map.of(
                "key", "BEARISH_CATALYST",
                "title", "情景 B · 利空" + symbol,
                "trigger", bearTrigger,
                "verdictTag", bearTag,
                "tone", "bear",
                "analysis", bearAction
        ));
        list.add(Map.of(
                "key", "INLINE_CHOP",
                "title", "情景 C · 符合预期 / 双向扫损风控",
                "trigger", "实值接近预期或分项互相矛盾（如非农强但失业率升）",
                "verdictTag", "黑窗 HALT 保护 · 防双扫",
                "tone", "warn",
                "analysis", chopAction
        ));
        return list;
    }

    private static String scenarioTrigger(InstrumentSpec spec, EconomicCalendarService.CalendarItem event, MarketDirection direction) {
        int relation = goldDirectionMultiplier(spec, event);
        if (relation == 0) {
            return direction == MarketDirection.BULLISH ? "价格向上突破当前结构" : "价格向下跌破当前结构";
        }
        boolean sameAsGold = direction.sign() == relation;
        String signal = switch (event.goldImpactMode()) {
            case "NEUTRAL_VOLATILITY" -> sameAsGold ? "措辞偏鸽派" : "措辞偏鹰派";
            case "DIRECT_GOLD" -> sameAsGold ? "实值高于预期" : "实值低于预期";
            default -> sameAsGold ? "实值低于预期" : "实值高于预期";
        };
        return event.currency() + " 事件" + signal + " → "
                + (direction == MarketDirection.BULLISH ? "利多 " : "利空 ") + spec.symbol();
    }

    // The legacy gold catalyst convention treats a stronger event currency as bearish gold.
    private static int goldDirectionMultiplier(InstrumentSpec spec, EconomicCalendarService.CalendarItem event) {
        if (event == null) return 0;
        String currency = event.currency();
        if (currency.equalsIgnoreCase(spec.baseCurrency())) return -1;
        if (currency.equalsIgnoreCase(spec.quoteCurrency())) return 1;
        return spec.assetClass() == AssetClass.METAL && ("ALL".equals(currency) || "GEO".equals(currency)) ? 1 : 0;
    }

    private static Map<String, Object> buildPostEventVerdict(
            InstrumentSpec spec,
            EconomicCalendarService.CalendarItem ev,
            String techBias,
            long nowUtcMs,
            CalendarRules rules
    ) {
        if (ev != null && "TEMPLATE".equalsIgnoreCase(ev.source())) {
            return Map.of("published", false, "summary", "当前为兜底日程，建议同步真实日历。");
        }
        if (ev == null || nowUtcMs < ev.eventUtcMs() || ev.actual() == null || ev.actual().isBlank() || "PENDING".equals(ev.surpriseDirection())) {
            return Map.of("published", false, "summary", "该事件尚未公布实值，当前处于事件前指标联动预判阶段。");
        }
        String symbol = spec.symbol();
        String surprise = ev.surpriseDirection();
        int goldDirection = switch (surprise) {
            case "BULLISH_GOLD" -> 1;
            case "BEARISH_GOLD" -> -1;
            default -> 0;
        };
        var symbolBias = MarketDirection.fromSign(goldDirection * goldDirectionMultiplier(spec, ev));
        boolean aligned = symbolBias != MarketDirection.NEUTRAL && symbolBias.name().equals(techBias);
        String dirCn = (symbolBias == MarketDirection.BULLISH ? "利多 " : "利空 ") + symbol;
        String summary;
        if (symbolBias == MarketDirection.NEUTRAL) {
            summary = String.format(Locale.ROOT, "实值(%s) vs 预期(%s)，该事件对 %s 无明确方向，当前技术结构为 %s。",
                    ev.actual(), ev.forecast(), symbol, techBias);
        } else if (aligned) {
            summary = String.format(Locale.ROOT, "【基本面 × 技术面共振】实值(%s) vs 预期(%s) 判定为「%s」，与当前 %s 技术面(%s) 同向共振，趋势延续概率高。",
                    ev.actual(), ev.forecast(), dirCn, symbol, techBias);
        } else {
            summary = String.format(Locale.ROOT, "【基本面 × 技术面背离】实值(%s) vs 预期(%s) 判定为「%s」，但当前 %s 技术面为 %s，警惕剧烈洗盘或趋势拐点切换。",
                    ev.actual(), ev.forecast(), dirCn, symbol, techBias);
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("published", true);
        map.put("surpriseDirection", surprise);
        map.put("symbolSurpriseBias", symbolBias.name());
        map.put("alignedWithTechnical", aligned);
        Double z = rules.surpriseZScore(ev.currency(), ev.category(), ev.eventName(), ev.actual(), ev.forecast());
        if (z != null) {
            map.put("surpriseZScore", z);
            map.put("surpriseMateriality", Math.abs(z) >= 1 ? "MATERIAL" : "WITHIN_NOISE");
            if (Math.abs(z) < 1) {
                map.put("symbolSurpriseBias", "NEUTRAL");
                map.put("alignedWithTechnical", false);
                summary = "实值偏离不足一个典型标准差，不作为方向确认。";
            }
        }
        map.put("summary", summary);
        return map;
    }

    private static String computeEventPhase(EconomicCalendarService.CalendarItem ev, long nowUtcMs) {
        if (nowUtcMs >= ev.blackoutStartUtcMs() && nowUtcMs <= ev.blackoutEndUtcMs()) return "BLACKOUT_ACTIVE";
        long diffSec = (ev.eventUtcMs() - nowUtcMs) / 1000L;
        if (diffSec > 86_400L) return "UPCOMING_FAR";
        if (diffSec > 3_600L) return "PRE_EVENT_24H";
        if (diffSec > 0L) return "PRE_EVENT_1H";
        if (diffSec >= -14_400L) return "POST_EVENT_RECENT";
        return "ARCHIVED";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> loadSymbolRadar(Path dashboardDataDir, String symbol) {
        if (dashboardDataDir == null) return Map.of();
        Path radarFile = dashboardDataDir.resolve("indicators_radar.json");
        if (!Files.exists(radarFile)) return Map.of();
        try {
            Map<String, Object> root = MAPPER.readValue(radarFile.toFile(), new TypeReference<>() {});
            Object syms = root.get("symbols");
            if (syms instanceof Map<?, ?> sm && sm.get(symbol) instanceof Map<?, ?> tfMap) {
                return (Map<String, Map<String, Object>>) tfMap;
            }
        } catch (Exception ex) {
            log.debug("Failed to read indicator radar snapshot {}: {}", radarFile, ex.getMessage());
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadSymbolLatestMatrix(Path dashboardDataDir, String symbol) {
        if (dashboardDataDir == null) return null;
        Path matFile = dashboardDataDir.resolve("matrix_snapshots.json");
        if (!Files.exists(matFile)) return null;
        try {
            Map<String, Object> root = MAPPER.readValue(matFile.toFile(), new TypeReference<>() {});
            Object latest = root.get("latestBySymbol");
            if (latest instanceof Map<?, ?> lm && lm.get(symbol) instanceof Map<?, ?> snap) {
                return (Map<String, Object>) snap;
            }
        } catch (Exception ex) {
            log.debug("Failed to read matrix snapshot {}: {}", matFile, ex.getMessage());
        }
        return null;
    }

    private static double toDouble(Object v, double fallback) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : fallback;
        }
        return fallback;
    }

    private static String fmtPrice(double v, int decimals) {
        if (v <= 0 || !Double.isFinite(v)) return "--";
        return String.format(Locale.ROOT, "%." + decimals + "f", v);
    }
}
