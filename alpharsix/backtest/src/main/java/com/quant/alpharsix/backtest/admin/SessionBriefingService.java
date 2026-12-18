package com.quant.alpharsix.backtest.admin;

import com.quant.alpharsix.backtest.report.DashboardGeneration;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.quant.alpharsix.ai.advisor.HybridAiAlpharsixAdvisor;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.config.AiTaskType;
import com.quant.alpharsix.ai.service.AlpharsixStructuredAiService;
import com.quant.alpharsix.backtest.loader.EconomicCalendarService;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.backtest.metrics.DirectionalForecastSynthesizer;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Automated / On-Demand AI Session Briefing Service (Asia / London / New York sessions).
 * Aggregates:
 *  - Multi-symbol 8-TF alpharsix matrix (dashboard_data/matrix_snapshots.json)
 *  - Key levels matrix & indicator radar (dashboard_data/indicators_radar.json)
 *  - Cross-asset macro factors (MacroFactorService: DXY / US10Y / VIX / WTI)
 *  - Upcoming high-impact economic calendar events (EconomicCalendarService)
 * Persists up to 30 briefings to output/session_briefings.json with per-(date, session) deduplication.
 */
public final class SessionBriefingService {
    private static final Logger log = LoggerFactory.getLogger(SessionBriefingService.class);
    private static final ObjectMapper MAPPER = com.quant.alpharsix.ai.util.JsonYamlMappers.prettyJson();
    private static final ZoneId BJT = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter BJT_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter BJT_FULL_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final int MAX_ARCHIVE = 30;

    private final Path outputDir;
    private final Path briefingsFile;
    private final MacroFactorService macroFactorService;
    private final ReentrantLock genLock = new ReentrantLock();

    public SessionBriefingService(Path outputDir, MacroFactorService macroFactorService) {
        this.outputDir = outputDir;
        this.briefingsFile = outputDir.resolve("session_briefings.json");
        this.macroFactorService = macroFactorService;
    }

    public List<Map<String, Object>> listBriefings() {
        if (!Files.exists(briefingsFile)) {
            return List.of();
        }
        try {
            List<Map<String, Object>> list = MAPPER.readValue(briefingsFile.toFile(), new TypeReference<>() {});
            return list != null ? list : List.of();
        } catch (Exception ex) {
            log.warn("Failed to read session briefings: {}", ex.getMessage());
            return List.of();
        }
    }

    public static String inferCurrentSessionCode(Instant now) {
        int bjtHour = now.atZone(BJT).getHour();
        if (bjtHour >= 6 && bjtHour < 14) {
            return "ASIA";
        }
        if (bjtHour >= 14 && bjtHour < 19) {
            return "LONDON";
        }
        return "NEW_YORK";
    }

    public static String sessionLabelCn(String code) {
        return switch (code == null ? "" : code.toUpperCase(Locale.ROOT)) {
            case "ASIA" -> "亚盘前瞻";
            case "LONDON" -> "欧盘前瞻";
            default -> "美盘前瞻";
        };
    }

    public Map<String, Object> generateOrGet(
            String requestedSession,
            String focusSymbol,
            boolean forceRegenerate,
            boolean pushWebhook,
            AiAdvisorConfig aiConfig,
            IndicatorConfig indicatorConfig,
            EconomicCalendarService calendarService,
            InstrumentRegistry registry
    ) throws IOException {
        genLock.lock();
        try {
            Instant now = Instant.now();
            String sessionCode = (requestedSession == null || requestedSession.isBlank() || "AUTO".equalsIgnoreCase(requestedSession))
                    ? inferCurrentSessionCode(now)
                    : requestedSession.trim().toUpperCase(Locale.ROOT);
            if (!List.of("ASIA", "LONDON", "NEW_YORK").contains(sessionCode)) {
                sessionCode = inferCurrentSessionCode(now);
            }
            String symbol = (focusSymbol == null || focusSymbol.isBlank()) ? "XAUUSD" : focusSymbol.trim().toUpperCase(Locale.ROOT);
            String dateBjt = now.atZone(BJT).format(BJT_DATE_FMT);
            String dedupId = dateBjt + "_" + sessionCode + "_" + symbol;

            List<Map<String, Object>> existing = new ArrayList<>(listBriefings());
            if (!forceRegenerate) {
                for (Map<String, Object> item : existing) {
                    if (dedupId.equals(item.get("briefingId"))) {
                        Map<String, Object> hit = new LinkedHashMap<>(item);
                        hit.put("fromCache", true);
                        return hit;
                    }
                }
            }

            // 1. Gather multi-symbol matrix & indicator/key-levels context
            Path dashDir = DashboardGeneration.active(outputDir);
            JsonNode matrixRoot = readJsonQuietly(dashDir.resolve("matrix_snapshots.json"));
            JsonNode radarRoot = readJsonQuietly(dashDir.resolve("indicators_radar.json"));
            Map<String, Object> macroCtx = macroFactorService != null
                    ? macroFactorService.getContext(false)
                    : Map.of("alpharsixLabel", "未同步", "summary", "");

            List<EconomicCalendarService.CalendarItem> calendarEvents = calendarService != null && registry != null
                    ? calendarService.listForecastEvents(registry) : null;
            List<EconomicCalendarService.CalendarItem> upcoming24h = calendarEvents != null
                    ? relevantEvents(calendarEvents, symbol, now.toEpochMilli()) : List.of();
            var synthesis = DirectionalForecastSynthesizer
                    .fromDashboardContext(dashDir, symbol, now.toEpochMilli(), macroFactorService, macroCtx, calendarEvents);

            // Extract focus symbol metrics
            JsonNode latestSym = matrixRoot != null ? matrixRoot.path("latestBySymbol").path(symbol) : null;
            int alignScore = latestSym != null && !latestSym.isMissingNode() ? latestSym.path("overallAlignmentScore").asInt(0) : 0;
            String h1Alpharsix = latestSym != null ? latestSym.path("states").path("H1").path("alpharsix").asText("UNKNOWN") : "UNKNOWN";
            String h1Dir = latestSym != null ? latestSym.path("states").path("H1").path("direction").asText("NEUTRAL") : "NEUTRAL";
            String h4Alpharsix = latestSym != null ? latestSym.path("states").path("H4").path("alpharsix").asText("UNKNOWN") : "UNKNOWN";
            String h4Dir = latestSym != null ? latestSym.path("states").path("H4").path("direction").asText("NEUTRAL") : "NEUTRAL";
            String m15Alpharsix = latestSym != null ? latestSym.path("states").path("M15").path("alpharsix").asText("UNKNOWN") : "UNKNOWN";

            JsonNode symRadar = radarRoot != null ? radarRoot.path("symbols").path(symbol) : null;
            JsonNode h1Ind = symRadar != null ? symRadar.path("H1") : null;
            double livePrice = 0.0;
            if (h1Ind != null) {
                livePrice = h1Ind.has("close") ? h1Ind.path("close").asDouble(0.0) : h1Ind.path("closePrice").asDouble(0.0);
            }
            double rsiH1 = h1Ind != null ? h1Ind.path("rsi14").asDouble(50.0) : 50.0;
            double pocH1 = h1Ind != null ? h1Ind.path("pocPrice").asDouble(0.0) : 0.0;

            JsonNode klNode = radarRoot != null ? radarRoot.path("keyLevelsBySymbol").path(symbol) : null;
            double bullBearPivot = klNode != null && klNode.has("bullBearPivot") ? klNode.path("bullBearPivot").asDouble(pocH1) : pocH1;
            List<String> topResist = new ArrayList<>();
            List<String> topSupport = new ArrayList<>();
            if (klNode != null && klNode.path("confluenceZones").isArray()) {
                for (JsonNode z : klNode.path("confluenceZones")) {
                    String role = z.path("role").asText("");
                    String desc = String.format(Locale.US, "%.2f (%s, 强度%d)",
                            z.path("centerPrice").asDouble(), z.path("summary").asText(""), z.path("strength").asInt());
                    if ("RESISTANCE".equals(role) && topResist.size() < 2) {
                        topResist.add(desc);
                    } else if ("SUPPORT".equals(role) && topSupport.size() < 2) {
                        topSupport.add(desc);
                    }
                }
            }

            // Build text context for AI prompt
            StringBuilder ctxText = new StringBuilder();
            ctxText.append("Research scenario heuristic (not calibrated): ")
                    .append(synthesis.status()).append(", ").append(synthesis.bias())
                    .append(", score=").append(synthesis.score()).append(", confidence=").append(synthesis.confidence())
                    .append(", event risk=").append(synthesis.calendarRiskLevel()).append("\n");
            ctxText.append("时段: ").append(sessionLabelCn(sessionCode))
                    .append(" (北京时间 ").append(now.atZone(BJT).format(BJT_FULL_FMT)).append(")\n");
            ctxText.append("主观察品种: ").append(symbol).append(" 现价=").append(livePrice > 0 ? String.format(Locale.US, "%.4g", livePrice) : "待同步")
                    .append("，8周期共振分=").append(alignScore)
                    .append("，M15=").append(m15Alpharsix)
                    .append("，H1=").append(h1Alpharsix).append("(").append(h1Dir).append(")")
                    .append("，H4=").append(h4Alpharsix).append("(").append(h4Dir).append(")")
                    .append("，H1 RSI=").append(String.format(Locale.US, "%.1f", rsiH1)).append("\n");
            ctxText.append("关键点位: 多空分水岭=").append(bullBearPivot > 0 ? String.format(Locale.US, "%.5g", bullBearPivot) : "--")
                    .append("；上方强阻=").append(topResist.isEmpty() ? "暂缺" : String.join(" / ", topResist))
                    .append("；下方强撑=").append(topSupport.isEmpty() ? "暂缺" : String.join(" / ", topSupport)).append("\n");
            ctxText.append("跨资产宏观风向: ").append(macroCtx.getOrDefault("alpharsixLabel", "平稳"))
                    .append(" - ").append(macroCtx.getOrDefault("summary", "")).append("\n");
            ctxText.append("未来24小时高危财经日历: ");
            if (upcoming24h.isEmpty()) {
                ctxText.append("无重大高危事件，以纯技术结构主导。\n");
            } else {
                for (EconomicCalendarService.CalendarItem ev : upcoming24h) {
                    String evBjt = Instant.ofEpochMilli(ev.eventUtcMs()).atZone(BJT).format(BJT_FULL_FMT);
                    ctxText.append("[").append(evBjt).append(" BJT ").append(ev.currency()).append(" ").append(ev.eventName())
                            .append(" 预期:").append(ev.forecast()).append("]; ");
                }
                ctxText.append("\n");
            }

            // Deterministic quantitative synthesis fallback (always rich and immediately useful even without LLM key)
            AlpharsixStructuredAiService.StructuredSessionBriefingOutput fallback = buildQuantitativeFallback(
                    sessionCode, symbol, livePrice, alignScore, h1Alpharsix, h1Dir, h4Alpharsix, h4Dir,
                    rsiH1, bullBearPivot, topResist, topSupport, macroCtx, upcoming24h
            );

            AiAdvisorConfig effectiveAi = aiConfig != null ? aiConfig : AiAdvisorConfig.defaults();
            String generatedBy = "QUANT_SYNTHESIS";
            AlpharsixStructuredAiService.StructuredSessionBriefingOutput finalOut = fallback;
            long t0 = System.currentTimeMillis();
            if ("live".equalsIgnoreCase(effectiveAi.getMode())) {
                try (HybridAiAlpharsixAdvisor advisor = new HybridAiAlpharsixAdvisor(effectiveAi)) {
                    finalOut = advisor.generateSessionBriefing(sessionLabelCn(sessionCode), ctxText.toString(), fallback);
                    generatedBy = (finalOut == fallback) ? "QUANT_FALLBACK" : ("AI_" + advisor.describeEffectiveModel(AiTaskType.SESSION_BRIEFING));
                } catch (Exception ex) {
                    log.warn("Session briefing AI invocation fell back to quantitative synthesis: {}", ex.getMessage());
                }
            }
            long elapsedMs = System.currentTimeMillis() - t0;

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("briefingId", dedupId);
            record.put("dateBjt", dateBjt);
            record.put("sessionCode", sessionCode);
            record.put("sessionLabel", sessionLabelCn(sessionCode));
            record.put("symbol", symbol);
            record.put("generatedAtUtcMs", now.toEpochMilli());
            record.put("generatedAtBjt", now.atZone(BJT).format(BJT_FULL_FMT) + " BJT");
            record.put("generatedBy", generatedBy);
            record.put("forecastSynthesis", synthesis);
            record.put("elapsedMs", elapsedMs);
            record.put("fromCache", false);
            record.put("livePrice", livePrice);
            record.put("overallAlignmentScore", alignScore);
            record.put("macroAlpharsixLabel", macroCtx.getOrDefault("alpharsixLabel", "平稳"));
            record.put("headline", finalOut.headline());
            record.put("marketBias", synthesis.bias());
            record.put("macroThemeCn", finalOut.macroThemeCn());
            record.put("keyFocusPoints", finalOut.keyFocusPoints() != null ? finalOut.keyFocusPoints() : List.of());
            record.put("bullScenarioCn", finalOut.bullScenarioCn());
            record.put("bearScenarioCn", finalOut.bearScenarioCn());
            record.put("riskWarningCn", finalOut.riskWarningCn());
            record.put("upcomingEventCount", upcoming24h.size());

            existing.removeIf(item -> dedupId.equals(item.get("briefingId")));
            existing.add(0, record);
            if (existing.size() > MAX_ARCHIVE) {
                existing = new ArrayList<>(existing.subList(0, MAX_ARCHIVE));
            }
            saveAllAtomic(existing);

            if (pushWebhook && indicatorConfig != null && indicatorConfig.getAlerts().isWebhookEnabled()
                    && !indicatorConfig.getAlerts().getWebhookUrl().isBlank()) {
                pushBriefingToWebhook(indicatorConfig.getAlerts().getWebhookUrl(), record);
            }

            return record;
        } finally {
            genLock.unlock();
        }
    }

    static List<EconomicCalendarService.CalendarItem> relevantEvents(
            List<EconomicCalendarService.CalendarItem> events, String symbol, long nowMs) {
        return events.stream()
                .filter(e -> e.affectedSymbols().contains(symbol))
                .filter(e -> e.eventUtcMs() >= nowMs - 3_600_000L && e.eventUtcMs() <= nowMs + 24L * 3_600_000L)
                .filter(e -> "HIGH".equalsIgnoreCase(e.importance())
                        || "EXTREME".equalsIgnoreCase(e.goldSensitivity())
                        || "HIGH".equalsIgnoreCase(e.goldSensitivity()))
                .limit(5)
                .toList();
    }

    private AlpharsixStructuredAiService.StructuredSessionBriefingOutput buildQuantitativeFallback(
            String sessionCode,
            String symbol,
            double livePrice,
            int alignScore,
            String h1Alpharsix,
            String h1Dir,
            String h4Alpharsix,
            String h4Dir,
            double rsiH1,
            double bullBearPivot,
            List<String> topResist,
            List<String> topSupport,
            Map<String, Object> macroCtx,
            List<EconomicCalendarService.CalendarItem> upcoming24h
    ) {
        String sessCn = sessionLabelCn(sessionCode);
        String bias = alignScore >= 25 ? "BULLISH" : alignScore <= -25 ? "BEARISH" : "NEUTRAL";
        String biasCn = "BULLISH".equals(bias) ? "偏多主导" : "BEARISH".equals(bias) ? "偏空承压" : "震荡蓄势";
        String headline = String.format(Locale.ROOT, "%s %s · %s（8周期共振 %+d，%s）",
                symbol, sessCn, biasCn, alignScore, macroCtx.getOrDefault("alpharsixLabel", "跨资产平稳"));
        String macroTheme = String.valueOf(macroCtx.getOrDefault("summary", "跨资产联动平稳，以品种自身多周期技术结构主导。"));

        String pivotStr = bullBearPivot > 0 ? String.format(Locale.US, "%.5g", bullBearPivot) : "待同步";
        String resistStr = topResist.isEmpty() ? "关注前高与 BOLL 上轨" : topResist.get(0);
        String supportStr = topSupport.isEmpty() ? "关注前低与 BOLL 下轨" : topSupport.get(0);

        List<String> points = new ArrayList<>();
        points.add(String.format(Locale.ROOT, "多周期结构：H1 %s(%s) / H4 %s(%s)，H1 RSI=%.1f。",
                h1Alpharsix, h1Dir, h4Alpharsix, h4Dir, rsiH1));
        points.add("多空分水岭：" + pivotStr + "（站稳偏多延续，失守转弱回撤）。");
        points.add("关键共振阻力：" + resistStr + "；关键共振支撑：" + supportStr + "。");
        if (!upcoming24h.isEmpty()) {
            EconomicCalendarService.CalendarItem next = upcoming24h.get(0);
            String tBjt = Instant.ofEpochMilli(next.eventUtcMs()).atZone(BJT).format(BJT_FULL_FMT);
            points.add("核心事件催化：" + tBjt + " BJT " + next.currency() + "「" + next.eventName() + "」（预期 " + next.forecast() + "）。");
        }

        String bullScen = String.format(Locale.ROOT,
                "若价格企稳多空分水岭(%s)上方并出现 M15/H1 多头动能共振，优先顺势看向上方阻力带（%s）；突破前谨防等高点扫损回踩。",
                pivotStr, resistStr);
        String bearScen = String.format(Locale.ROOT,
                "若跌破分水岭(%s)且资金流 CVD 持续转负，则结构偏向回踩下方共振支撑（%s）；若遇长下影资金炸弹吸收切忌低位追空。",
                pivotStr, supportStr);
        String riskWarn = upcoming24h.isEmpty()
                ? "未来 24h 暂无极端高危宏观数据，但欧美盘交接时段仍需防范流动性扫损，引擎触发 HALT 时严格空仓观望。"
                : String.format(Locale.ROOT, "未来 24h 有 %d 项高危财经数据，公布前后黑窗期引擎将自动触发 HALT 硬锁并静默指标告警，切勿在黑窗内重仓博弈。", upcoming24h.size());

        return new AlpharsixStructuredAiService.StructuredSessionBriefingOutput(
                headline, bias, macroTheme, points, bullScen, bearScen, riskWarn
        );
    }

    private void pushBriefingToWebhook(String webhookUrl, Map<String, Object> rec) {
        try {
            long nowMs = System.currentTimeMillis();
            WebhookAlertNotifier notifier = new WebhookAlertNotifier(webhookUrl, nowMs - 60_000L);
            String symbol = String.valueOf(rec.get("symbol"));
            String title = "【" + rec.get("sessionLabel") + "】" + rec.get("headline");
            String msg = rec.get("macroThemeCn") + "\n多头情景：" + rec.get("bullScenarioCn")
                    + "\n空头情景：" + rec.get("bearScenarioCn")
                    + "\n风控提醒：" + rec.get("riskWarningCn");
            MarketDirection dir = "BULLISH".equals(rec.get("marketBias")) ? MarketDirection.BULLISH
                    : "BEARISH".equals(rec.get("marketBias")) ? MarketDirection.BEARISH : MarketDirection.NEUTRAL;
            AlertSignal sig = new AlertSignal(
                    "BRIEF_" + rec.get("briefingId") + "_" + nowMs,
                    symbol,
                    Timeframe.H1,
                    nowMs,
                    "SESSION_BRIEFING",
                    "BRIEFING",
                    "HIGH",
                    dir,
                    rec.get("livePrice") instanceof Number n ? n.doubleValue() : 0.0,
                    MarketAlpharsix.NORMAL_MOMENTUM,
                    true,
                    title,
                    msg
            );
            notifier.notifyAlert(sig);
        } catch (Exception ex) {
            log.warn("Failed to push session briefing to webhook: {}", ex.getMessage());
        }
    }

    private static JsonNode readJsonQuietly(Path path) {
        if (!Files.exists(path)) {
            return null;
        }
        try {
            return MAPPER.readTree(path.toFile());
        } catch (Exception ex) {
            return null;
        }
    }

    private void saveAllAtomic(List<Map<String, Object>> list) throws IOException {
        Files.createDirectories(briefingsFile.getParent());
        Path tmp = briefingsFile.getParent().resolve(".session_briefings.tmp_" + System.nanoTime());
        MAPPER.writeValue(tmp.toFile(), list);
        try {
            Files.move(tmp, briefingsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, briefingsFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
