package com.quant.alpharsix.server.framework.config;

import com.quant.alpharsix.ai.cache.DeterministicAiResponseCache;
import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.ChartNotesService;
import com.quant.alpharsix.backtest.admin.ConfigHistoryService;
import com.quant.alpharsix.backtest.admin.CustomAlertService;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.backtest.admin.SessionBriefingService;
import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.datasource.KlineDataSourceManager;
import com.quant.alpharsix.backtest.loader.MacroFactorService;
import com.quant.alpharsix.backtest.loader.WebhookAlertNotifier;
import com.quant.alpharsix.common.spi.HotStateStore;
import com.quant.alpharsix.server.framework.web.SseEventGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AlpharsixServerProperties.class)
class PortalServicesConfig {

    @Bean
    AdminEventBus adminEventBus(ApplicationEventPublisher events, HotStateStore hotStateStore) {
        DeterministicAiResponseCache.setSharedHotStateStore(hotStateStore);
        WebhookAlertNotifier.setDedupStore(hotStateStore);
        var bus = new AdminEventBus(hotStateStore);
        bus.addPublishListener((type, payload) -> events.publishEvent(new SseEventGateway.PortalEvent(type, payload)));
        return bus;
    }

    @Bean
    Mt5LocalQuoteStore localQuotes(AlpharsixServerProperties properties, HotStateStore hotStateStore) {
        return new Mt5LocalQuoteStore(properties.resolveOutputDir(), hotStateStore);
    }

    @Bean
    ExternalDataSourceHub externalSources(AlpharsixServerProperties properties) {
        return new ExternalDataSourceHub(properties.resolveSiblingConfig("external-sources.yaml"));
    }

    @Bean
    KlineDataSourceManager klineSources(AlpharsixServerProperties properties, ExternalDataSourceHub sources,
                                       Mt5LocalQuoteStore localQuotes) {
        return new KlineDataSourceManager(properties.resolveSiblingConfig("kline-datasources.yaml"),
                properties.resolveTickDir(), sources.httpFactory(), localQuotes);
    }

    @Bean
    MacroFactorService macroFactors(AlpharsixServerProperties properties, ExternalDataSourceHub sources) {
        return new MacroFactorService(properties.resolveOutputDir(), sources.httpFactory(), sources::getConfigSnapshot,
                (toId, reason) -> {
                    try {
                        String fromId = sources.getConfigSnapshot().getMacro().getActiveSourceId();
                        sources.switchMacroSource(toId, "AUTO_SYNC_FAILOVER", reason);
                        sources.notifyDataSourceFailoverAsync("MACRO", fromId, toId, "AUTO_SYNC_FAILOVER", reason);
                    } catch (Exception ex) {
                        log.warn("Failed to persist macro auto-failover: {}", ex.getMessage());
                    }
                }, properties.resolveSiblingConfig("macro-sensitivity.yaml"));
    }

    @Bean
    SessionBriefingService sessionBriefings(AlpharsixServerProperties properties, MacroFactorService macroFactors) {
        return new SessionBriefingService(properties.resolveOutputDir(), macroFactors);
    }

    @Bean
    CustomAlertService customAlerts(AlpharsixServerProperties properties) {
        return new CustomAlertService(properties.resolveSiblingConfig("custom-alerts.yaml"), properties.resolveOutputDir());
    }

    @Bean
    ChartNotesService chartNotes(AlpharsixServerProperties properties) {
        return new ChartNotesService(properties.resolveOutputDir());
    }

    @Bean
    Mt5StrategyControlService mt5Control(AlpharsixServerProperties properties, AdminEventBus bus, ExternalDataSourceHub sources,
                                         HotStateStore hotStateStore) {
        return new Mt5StrategyControlService(properties.resolveSiblingConfig("mt5-strategies.yaml"),
                properties.resolveOutputDir(), bus,
                msg -> sources.notifyDataSourceFailoverAsync("MT5_RISK", "GUARD", "PAUSE_NEW", "SYSTEM_RISK", msg),
                hotStateStore);
    }

    @Bean
    Mt5BacktestService mt5Backtest(AlpharsixServerProperties properties, AdminEventBus bus) {
        return new Mt5BacktestService(properties.resolveSiblingConfig("mt5-backtest.yaml"),
                properties.resolveOutputDir(), bus, () -> loadAiConfig(properties.resolveAiConfigPath()));
    }

    @Bean
    ConfigHistoryService configHistory(AlpharsixServerProperties properties) {
        Map<String, Path> managed = new LinkedHashMap<>();
        managed.put("engine", properties.resolveEngineConfigPath());
        managed.put("instruments", properties.resolveInstrumentsPath());
        managed.put("indicators", properties.resolveSiblingConfig("indicators-default.yaml"));
        managed.put("ai", properties.resolveAiConfigPath());
        managed.put("scheduler", properties.resolveSiblingConfig("scheduler-default.yaml"));
        managed.put("datasources", properties.resolveSiblingConfig("kline-datasources.yaml"));
        managed.put("external_sources", properties.resolveSiblingConfig("external-sources.yaml"));
        managed.put("custom_alerts", properties.resolveSiblingConfig("custom-alerts.yaml"));
        managed.put("mt5_strategies", properties.resolveSiblingConfig("mt5-strategies.yaml"));
        managed.put("mt5_backtest", properties.resolveSiblingConfig("mt5-backtest.yaml"));
        managed.put("ui_preferences", properties.resolveSiblingConfig("ui-preferences.yaml"));
        managed.put("alpha_rsi_harness", properties.resolveSiblingConfig("alpha-rsi-harness.yaml"));
        return new ConfigHistoryService(properties.resolveConfigDir(), managed);
    }

    private static AiAdvisorConfig loadAiConfig(Path path) {
        try {
            return Files.exists(path) ? AiAdvisorConfig.loadYaml(path) : AiAdvisorConfig.defaults();
        } catch (IOException ex) {
            log.warn("Could not load AI configuration, using defaults");
            return AiAdvisorConfig.defaults();
        }
    }
}
