package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.datasource.ExternalSourcesConfig;
import com.quant.alpharsix.backtest.loader.SyntheticTickFeed;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.backtest.metrics.AlertQualityEvaluator;
import com.quant.alpharsix.backtest.metrics.CrossSymbolAnalyticsCalculator;
import com.quant.alpharsix.common.enums.AssetClass;
import com.quant.alpharsix.common.enums.InstrumentProfile;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.StrategyBias;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AlertSignal;
import com.quant.alpharsix.common.model.EngineRunMeta;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.indicator.config.IndicatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class P0FeaturesTest {

    @Test
    void customAlertServiceCrudEvaluationOneShotAndAckStates(@TempDir Path tempDir) throws Exception {
        Path rulesPath = tempDir.resolve("custom-alerts.yaml");
        Path outDir = tempDir.resolve("output");
        CustomAlertService svc = new CustomAlertService(rulesPath, outDir);

        CustomAlertService.CustomAlertRule priceRule = new CustomAlertService.CustomAlertRule();
        priceRule.setSymbol("XAUUSD");
        priceRule.setConditionType("PRICE_ABOVE");
        priceRule.setThreshold(2650.0);
        priceRule.setOneShot(true);
        priceRule.setNote("黄金突破强阻力");
        CustomAlertService.CustomAlertRule created = svc.createRule(priceRule);
        assertFalse(created.getId().isBlank());
        assertEquals(1, svc.listRules().size());

        CustomAlertService.CustomAlertRule alignRule = new CustomAlertService.CustomAlertRule();
        alignRule.setSymbol("XAUUSD");
        alignRule.setConditionType("ALIGNMENT_ABOVE");
        alignRule.setThreshold(70.0);
        alignRule.setOneShot(false);
        alignRule.setCooldownSec(3600);
        svc.createRule(alignRule);

        // Snapshot meeting both thresholds
        Map<Timeframe, TimeframeAlpharsixState> states = new EnumMap<>(Timeframe.class);
        states.put(Timeframe.H1, new TimeframeAlpharsixState(
                Timeframe.H1, MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH,
                StrategyBias.TREND_FOLLOWING, 0.85, true, false, 1_700_000_000_000L,
                1.5, 0.8, 0.65, 0.9, 32.0, 35.0, 0.2, "TEST_TREND"));
        MultiTimeframeSnapshot snap = new MultiTimeframeSnapshot(
                "XAUUSD", 1_700_000_000_000L, 2655.5, 2.0, false, "",
                states, 80, 75, 70, 78, "强多头共振");

        List<AlertSignal> fired = svc.evaluateAgainstSnapshots(Map.of("XAUUSD", snap));
        assertEquals(2, fired.size(), "Both PRICE_ABOVE and ALIGNMENT_ABOVE should fire");
        assertTrue(fired.stream().allMatch(a -> "CUSTOM_ALERT".equals(a.category())));

        // One-shot rule should now be disabled; cooldown prevents second rule from re-firing immediately
        List<CustomAlertService.CustomAlertRule> afterRules = svc.listRules();
        CustomAlertService.CustomAlertRule reloadedPrice = afterRules.stream()
                .filter(r -> r.getId().equals(created.getId())).findFirst().orElseThrow();
        assertFalse(reloadedPrice.isEnabled(), "oneShot rule must auto-disable after firing");
        assertEquals(1, reloadedPrice.getTriggerCount());
        assertTrue(svc.evaluateAgainstSnapshots(Map.of("XAUUSD", snap)).isEmpty());

        // Ack / dismiss lifecycle
        String firstAlertId = fired.get(0).alertId();
        Map<String, CustomAlertService.AlertLifecycleState> ackMap =
                svc.updateAlertStates(List.of(firstAlertId), "ACKNOWLEDGED", "已复核入场位");
        assertEquals("ACKNOWLEDGED", ackMap.get(firstAlertId).status());
        assertEquals("已复核入场位", ackMap.get(firstAlertId).note());
        assertTrue(svc.deleteRule(created.getId()));
    }

    @Test
    void quietHoursMutingHandlesOvernightAndHighPriorityBypass() {
        IndicatorConfig.AlertConfig cfg = new IndicatorConfig.AlertConfig();
        cfg.setQuietHoursEnabled(true);
        cfg.setQuietHoursStartBjt(23);
        cfg.setQuietHoursEndBjt(7);
        cfg.setQuietHoursAllowHigh(true);

        long bjt02am = ZonedDateTime.of(2026, 6, 1, 2, 30, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        long bjt15pm = ZonedDateTime.of(2026, 6, 1, 15, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();

        assertTrue(WebhookAlertNotifier.isMutedByQuietHours(bjt02am, cfg, "MEDIUM"));
        assertTrue(WebhookAlertNotifier.isMutedByQuietHours(bjt02am, cfg, "INFO"));
        assertFalse(WebhookAlertNotifier.isMutedByQuietHours(bjt02am, cfg, "HIGH"), "HIGH should bypass when quietHoursAllowHigh=true");
        assertFalse(WebhookAlertNotifier.isMutedByQuietHours(bjt15pm, cfg, "INFO"));

        cfg.setQuietHoursAllowHigh(false);
        assertTrue(WebhookAlertNotifier.isMutedByQuietHours(bjt02am, cfg, "HIGH"));
    }

    @Test
    void supportsTelegramWebhookProviderInExternalSourcesConfig() {
        ExternalSourcesConfig cfg = ExternalSourcesConfig.builtInDefaults();
        ExternalSourcesConfig.WebhookChannelEntry tg = ExternalSourcesConfig.WebhookChannelEntry.of(
                "tg-desk", "Telegram 交易群", "TELEGRAM", true,
                "https://api.telegram.org/bot123:abc/sendMessage", "", "TG_CHAT_ID",
                true, true, false, "Telegram push channel"
        );
        cfg.getWebhooks().getChannels().add(tg);
        assertDoesNotThrow(cfg::validateAndNormalize);
    }

    @Test
    void evaluatesAlertQualityAndCrossSymbolAnalyticsEndToEnd() {
        InstrumentSpec xau = new InstrumentSpec("XAUUSD", AssetClass.METAL, InstrumentProfile.HIGH_BETA_METAL,
                "XAU", "USD", List.of("USD"), 0.10, 100.0, 1.0, 7.0, 8.0, 1.5, 3.0);
        InstrumentSpec eur = new InstrumentSpec("EURUSD", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "EUR", "USD", List.of("EUR", "USD"), 0.0001, 100_000.0, 1.0, 7.0, 2.5, 0.3, 0.6);
        InstrumentSpec jpy = new InstrumentSpec("USDJPY", AssetClass.FX_MAJOR, InstrumentProfile.LIQUID_MAJOR,
                "USD", "JPY", List.of("USD", "JPY"), 0.01, 100_000.0, 0.0067, 7.0, 3.0, 0.4, 0.8);

        EngineRunMeta meta = new EngineRunMeta("run_p0_test", "BACKTEST", "1.0.0", "hash123", "{}", Instant.now().toEpochMilli());
        AlpharsixEngineConfig engCfg = AlpharsixEngineConfig.defaults();
        IndicatorConfig indCfg = IndicatorConfig.defaults();
        indCfg.getAlerts().setCooldownSec(60);

        // Cover indicator warmup, multiple alpharsix changes, and bars after each alert.
        List<BatchExperimentRunner.SymbolTask> tasks = List.of(
                new BatchExperimentRunner.SymbolTask(xau, () -> SyntheticTickFeed.defaultDemo(xau, 6), List.of(), List.of()),
                new BatchExperimentRunner.SymbolTask(eur, () -> SyntheticTickFeed.defaultDemo(eur, 6), List.of(), List.of()),
                new BatchExperimentRunner.SymbolTask(jpy, () -> SyntheticTickFeed.defaultDemo(jpy, 6), List.of(), List.of())
        );
        List<SymbolBacktestPipeline.SymbolRunResult> results =
                BatchExperimentRunner.runMultiSymbol(meta, engCfg, indCfg, List.of(), tasks, null, 2, 300);

        AlertQualityEvaluator.AlertQualityReport quality = AlertQualityEvaluator.evaluate(results);
        assertNotNull(quality);
        assertTrue(quality.totalAlertsEvaluated() > 0, "Should evaluate directional indicator alerts");
        assertFalse(quality.byAlertType().isEmpty());

        CrossSymbolAnalyticsCalculator.CrossSymbolAnalyticsReport cross = CrossSymbolAnalyticsCalculator.compute(results);
        assertEquals(3, cross.symbolCount());
        assertFalse(cross.currencyStrengthByTf().get("H1").isEmpty(), "Should compute currency strength ranking");
        assertEquals(3, cross.correlationMatrix().symbols().size());
        assertEquals(3, cross.correlationMatrix().matrix().size());
        assertEquals(1.0, cross.correlationMatrix().matrix().get(0).get(0), 1e-6);
        assertEquals(3, cross.opportunities().size());
        assertTrue(cross.opportunities().get(0).clarityScore() >= cross.opportunities().get(2).clarityScore());
    }
}
