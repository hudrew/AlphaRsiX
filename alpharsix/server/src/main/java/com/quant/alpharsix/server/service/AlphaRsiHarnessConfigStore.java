package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.util.AtomicFileUtils;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.doubleVal;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.intVal;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.round4;

/**
 * Cohesive persistence & sanitization store for {@code alpha-rsi-harness.yaml}
 * extracted from {@link AlphaRsiPolicyGuard}.
 *
 * <p>Enforces quantitative safety hard floors and records config-history snapshots before atomic writes.</p>
 */
@Slf4j
final class AlphaRsiHarnessConfigStore {

    private static final String HARNESS_CONFIG_FILE = "alpha-rsi-harness.yaml";
    private static final String HARNESS_CONFIG_KEY = "alpha_rsi_harness";
    private static final Set<String> ALLOWED_PROVIDERS = Set.of(
            "auto", "deepseek", "dashscope", "openai", "openrouter", "ollama", "mock"
    );

    private final AlpharsixServerProperties properties;
    private final AlpharsixPortalContext portalContext;
    private final ObjectMapper yamlMapper;
    private final AtomicReference<AlphaRsiDtos.HarnessConfig> harnessConfig = new AtomicReference<>(
            AlphaRsiDtos.HarnessConfig.defaults()
    );

    AlphaRsiHarnessConfigStore(
            AlpharsixServerProperties properties,
            AlpharsixPortalContext portalContext,
            ObjectMapper yamlMapper) {
        this.properties = properties;
        this.portalContext = portalContext;
        this.yamlMapper = yamlMapper;
        this.harnessConfig.set(loadHarnessConfigSafe());
    }

    AlphaRsiDtos.HarnessConfig get() {
        return harnessConfig.get();
    }

    AlphaRsiDtos.HarnessConfig update(AlphaRsiDtos.HarnessConfig cfg) {
        if (cfg == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "Harness 配置不能为空");
        }
        AlphaRsiDtos.HarnessConfig sanitized = sanitizeHarnessConfig(cfg);
        persistHarnessConfig(sanitized);
        harnessConfig.set(sanitized);
        return sanitized;
    }

    AlphaRsiDtos.HarnessConfig reloadFromDisk() {
        AlphaRsiDtos.HarnessConfig reloaded = loadHarnessConfigSafe();
        harnessConfig.set(reloaded);
        return reloaded;
    }

    AlphaRsiDtos.HarnessConfig effectiveCampaignPolicy(AlphaRsiDtos.CampaignRecord campaign) {
        AlphaRsiDtos.HarnessConfig live = harnessConfig.get();
        Map<String, Object> p = campaign.harnessPolicy();
        if (p == null || p.isEmpty()) return live;
        return sanitizeHarnessConfig(new AlphaRsiDtos.HarnessConfig(
                intVal(p, "min_oos_trades", live.minOosTrades()),
                doubleVal(p, "min_wfa_profitable_fold_ratio", live.minWfaProfitableFoldRatio()),
                doubleVal(p, "min_oos_is_expectancy_ratio", live.minOosIsExpectancyRatio()),
                doubleVal(p, "min_stress_pf", live.minStressPf()),
                doubleVal(p, "min_plateau_retention", live.minPlateauRetention()),
                intVal(p, "max_mutated_params", live.maxMutatedParams()),
                campaign.maxGenerations(),
                live.earlyStopPatience(),
                live.maxTotalTokens(),
                live.defaultProvider(),
                live.defaultModel(),
                doubleVal(p, "trim_top_fraction", live.trimTopFraction() != null ? live.trimTopFraction() : 0.02),
                intVal(p, "trim_min_count", live.trimMinCount() != null ? live.trimMinCount() : 3),
                doubleVal(p, "max_correlation_existing", live.maxCorrelationExisting() != null ? live.maxCorrelationExisting() : 0.70),
                intVal(p, "min_embargo_sec", campaign.embargoSec() > 0 ? campaign.embargoSec() : (live.minEmbargoSec() != null ? live.minEmbargoSec() : 3600)),
                live.maxWallTimeMin(),
                doubleVal(p, "slippage_stress_multiplier", live.slippageStressMultiplier() != null ? live.slippageStressMultiplier() : 1.5),
                doubleVal(p, "plateau_perturb_ratio", live.plateauPerturbRatio() != null ? live.plateauPerturbRatio() : 0.10),
                live.roleModels()
        ));
    }

    private AlphaRsiDtos.HarnessConfig loadHarnessConfigSafe() {
        Path path = properties.resolveSiblingConfig(HARNESS_CONFIG_FILE);
        if (!Files.isRegularFile(path)) {
            return AlphaRsiDtos.HarnessConfig.defaults();
        }
        try {
            AlphaRsiDtos.HarnessConfig loaded = yamlMapper.readValue(path.toFile(), AlphaRsiDtos.HarnessConfig.class);
            return loaded != null ? sanitizeHarnessConfig(loaded) : AlphaRsiDtos.HarnessConfig.defaults();
        } catch (Exception ex) {
            AtomicFileUtils.backupCorruptFileQuietly(path);
            log.warn("Failed to load {}, falling back to defaults: {}", path, ex.getMessage());
            return AlphaRsiDtos.HarnessConfig.defaults();
        }
    }

    private void persistHarnessConfig(AlphaRsiDtos.HarnessConfig cfg) {
        Path path = properties.resolveSiblingConfig(HARNESS_CONFIG_FILE);
        try {
            if (portalContext != null && portalContext.getConfigHistoryService() != null) {
                portalContext.getConfigHistoryService().snapshotBeforeWrite(HARNESS_CONFIG_KEY, "ui_save");
            }
            AtomicFileUtils.writeStringAtomic(path, yamlMapper.writeValueAsString(cfg));
        } catch (Exception ex) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "持久化 Harness 配置失败: " + ex.getMessage());
        }
    }

    static AlphaRsiDtos.HarnessConfig sanitizeHarnessConfig(AlphaRsiDtos.HarnessConfig cfg) {
        AlphaRsiDtos.HarnessConfig def = AlphaRsiDtos.HarnessConfig.defaults();
        String provider = (cfg.defaultProvider() == null || cfg.defaultProvider().isBlank())
                ? def.defaultProvider()
                : cfg.defaultProvider().trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_PROVIDERS.contains(provider)) {
            provider = def.defaultProvider();
        }
        double trimFraction = cfg.trimTopFraction() != null ? cfg.trimTopFraction() : def.trimTopFraction();
        int trimMin = cfg.trimMinCount() != null ? cfg.trimMinCount() : def.trimMinCount();
        double maxCorr = cfg.maxCorrelationExisting() != null ? cfg.maxCorrelationExisting() : def.maxCorrelationExisting();
        int minEmbargo = cfg.minEmbargoSec() != null ? cfg.minEmbargoSec() : def.minEmbargoSec();
        int maxWallMin = cfg.maxWallTimeMin() != null ? cfg.maxWallTimeMin() : def.maxWallTimeMin();
        double stressMult = cfg.slippageStressMultiplier() != null ? cfg.slippageStressMultiplier() : def.slippageStressMultiplier();
        double plateauPerturb = cfg.plateauPerturbRatio() != null ? cfg.plateauPerturbRatio() : def.plateauPerturbRatio();
        Map<String, String> cleanRoles = new LinkedHashMap<>();
        if (cfg.roleModels() != null) {
            for (String roleKey : List.of("analyst", "strategist", "critic", "reflector")) {
                String v = cfg.roleModels().get(roleKey);
                if (v != null && !v.isBlank()) {
                    cleanRoles.put(roleKey, v.trim());
                }
            }
        }

        // Enforce quantitative hard floors (never weaken gates below safety floor)
        return new AlphaRsiDtos.HarnessConfig(
                Math.min(1000, Math.max(50, cfg.minOosTrades())),
                round4(Math.min(1.0, Math.max(0.50, cfg.minWfaProfitableFoldRatio()))),
                round4(Math.min(1.0, Math.max(0.40, cfg.minOosIsExpectancyRatio()))),
                round4(Math.min(5.0, Math.max(1.10, cfg.minStressPf()))),
                round4(Math.min(1.0, Math.max(0.60, cfg.minPlateauRetention()))),
                Math.min(5, Math.max(1, cfg.maxMutatedParams())),
                Math.min(100, Math.max(1, cfg.maxGenerations())),
                Math.min(20, Math.max(2, cfg.earlyStopPatience())),
                Math.min(2_000_000, Math.max(10_000, cfg.maxTotalTokens())),
                provider,
                cfg.defaultModel() == null ? "" : cfg.defaultModel().trim(),
                round4(Math.min(0.10, Math.max(0.01, trimFraction))),
                Math.min(20, Math.max(2, trimMin)),
                round4(Math.min(0.80, Math.max(0.30, maxCorr))),
                Math.min(86_400, Math.max(1800, minEmbargo)),
                Math.min(480, Math.max(10, maxWallMin)),
                round4(Math.min(5.0, Math.max(1.0, stressMult))),
                round4(Math.min(0.30, Math.max(0.05, plateauPerturb))),
                cleanRoles
        );
    }
}
