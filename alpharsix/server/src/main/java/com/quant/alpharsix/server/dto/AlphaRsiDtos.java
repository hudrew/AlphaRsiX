package com.quant.alpharsix.server.dto;

import java.util.List;
import java.util.Map;

public final class AlphaRsiDtos {
    private AlphaRsiDtos() {}

    public record SnapshotRecord(
            String schemaVersion,
            String runMode,
            String datasetRole,
            String sourceRefId,
            String profileId,
            String signalUid,
            long dealTicket,
            long magicNumber,
            String symbol,
            String direction,
            String signalAction,
            long openTimeUtcMs,
            Long closeTimeUtcMs,
            String sessionBucket,
            int hourUtc,
            int weekdayUtc,
            Double atrM1Pips,
            Double atrM5Pips,
            Double atrPctRank60m,
            Double move5sAtrRatio,
            Double move30sAtrRatio,
            Double spreadAtrRatio,
            Double spreadPips,
            Double distEma20Atr,
            Double tickRateZscore30s,
            String regimeState,
            Double expectedSlippagePips,
            Double netProfitUsd,
            Double rMultiple,
            Double mfeAtr,
            Double maeAtr,
            Long holdDurationSec,
            Integer minsToHighImpactEvent,
            Integer minsSinceHighImpactEvent,
            Double shadowRMultiple,
            Double shadowMfeAtr,
            Double shadowMaeAtr,
            Map<String, Object> extraFeatures
    ) {}

    public record ImportSnapshotsRequest(
            String runMode,
            String datasetRole,
            String sourceRefId,
            String profileId,
            String format,
            String content
    ) {}

    public record ImportFromMt5ArchiveRequest(
            String archiveId,
            String datasetRole,
            Long magicNumber,
            String profileId
    ) {}

    public record ImportSnapshotsResult(
            int totalParsed,
            int inserted,
            int skippedDuplicates,
            List<String> warnings
    ) {}

    public record AttributionSummary(
            int sampleCount,
            int executedCount,
            int filteredCount,
            double winRate,
            double profitFactor,
            double netProfitUsd,
            double expectancyUsd,
            double expectancyR,
            double maxDrawdownUsd,
            double avgWinUsd,
            double avgLossUsd,
            double payoffRatio,
            Double avgSlippagePips,
            Double liveVsBacktestSlippageDeltaPips,
            String computedBy,
            Map<String, Map<String, Object>> breakdownByRunMode
    ) {
        public AttributionSummary(
                int sampleCount,
                int executedCount,
                int filteredCount,
                double winRate,
                double profitFactor,
                double netProfitUsd,
                double expectancyUsd,
                double expectancyR,
                double maxDrawdownUsd,
                double avgWinUsd,
                double avgLossUsd,
                double payoffRatio,
                Double avgSlippagePips,
                Double liveVsBacktestSlippageDeltaPips,
                String computedBy) {
            this(sampleCount, executedCount, filteredCount, winRate, profitFactor, netProfitUsd,
                    expectancyUsd, expectancyR, maxDrawdownUsd, avgWinUsd, avgLossUsd, payoffRatio,
                    avgSlippagePips, liveVsBacktestSlippageDeltaPips, computedBy, Map.of());
        }
    }

    public record HeatmapRequest(
            String symbol,
            String runMode,
            Long magicNumber,
            String signalAction,
            Long fromUtcMs,
            Long toUtcMs,
            String xFactor,
            String yFactor,
            Integer bins,
            String metric
    ) {}

    public record HeatmapCell(
            int xIndex,
            int yIndex,
            String xLabel,
            String yLabel,
            int count,
            boolean lowSample,
            double metricValue,
            double expectancyR,
            double expectancyUsd,
            double profitFactor,
            double winRate,
            double medianR,
            double ci95LowR,
            double ci95HighR
    ) {}

    public record BucketStats(
            String label,
            int count,
            boolean lowSample,
            double expectancyR,
            double expectancyUsd,
            double profitFactor,
            double winRate,
            Double avgSlippagePips
    ) {}

    public record HeatmapResponse(
            String xFactor,
            String yFactor,
            String metric,
            int lowSampleThreshold,
            List<String> xLabels,
            List<String> yLabels,
            List<HeatmapCell> cells,
            List<BucketStats> xSeries,
            String computedBy,
            String valueSource
    ) {
        public HeatmapResponse(
                String xFactor,
                String yFactor,
                String metric,
                int lowSampleThreshold,
                List<String> xLabels,
                List<String> yLabels,
                List<HeatmapCell> cells,
                List<BucketStats> xSeries,
                String computedBy) {
            this(xFactor, yFactor, metric, lowSampleThreshold, xLabels, yLabels, cells, xSeries, computedBy, "EXECUTED");
        }
    }

    public record PercentileSummary(
            int count,
            double mean,
            double p25,
            double p50,
            double p75,
            double p90
    ) {}

    public record MfeMaeStats(
            PercentileSummary allMfeAtr,
            PercentileSummary allMaeAtr,
            PercentileSummary winMfeAtr,
            PercentileSummary winMaeAtr,
            PercentileSummary lossMfeAtr,
            PercentileSummary lossMaeAtr,
            Double avgMfeCaptureRatio,
            String mfeCaptureUnit
    ) {
        public MfeMaeStats(
                PercentileSummary allMfeAtr,
                PercentileSummary allMaeAtr,
                PercentileSummary winMfeAtr,
                PercentileSummary winMaeAtr,
                PercentileSummary lossMfeAtr,
                PercentileSummary lossMaeAtr,
                Double avgMfeCaptureRatio) {
            this(allMfeAtr, allMaeAtr, winMfeAtr, winMaeAtr, lossMfeAtr, lossMaeAtr, avgMfeCaptureRatio, "UNAVAILABLE");
        }
    }

    public record FilterValueAddStats(
            int filteredCount,
            int shadowPopulatedCount,
            int avoidedLossCount,
            int missedWinCount,
            Double avgShadowR,
            double netValueAddR,
            Double avgShadowMfeAtr,
            Double avgShadowMaeAtr
    ) {}

    public record EventWindowStats(
            String windowCode,
            String label,
            int count,
            boolean lowSample,
            double expectancyR,
            double profitFactor,
            double winRate
    ) {}

    public record ExitDiagnosticsRequest(
            String symbol,
            String runMode,
            Long magicNumber,
            Long fromUtcMs,
            Long toUtcMs
    ) {}

    public record MfeMaePoint(
            String signalUid,
            double maeAtr,
            double mfeAtr,
            double rMultiple,
            double netProfitUsd,
            boolean isWin
    ) {}

    public record ExitDiagnosticsResponse(
            int sampleCount,
            int executedCount,
            int filteredCount,
            MfeMaeStats mfeMae,
            FilterValueAddStats filterValueAdd,
            List<EventWindowStats> eventWindows,
            List<MfeMaePoint> scatterPoints,
            String computedBy
    ) {}

    public record ShadowBar(
            long timeUtcMs,
            double open,
            double high,
            double low,
            double close
    ) {}

    public record BackfillShadowRequest(
            String symbol,
            Double tpAtrMultiple,
            Double slAtrMultiple,
            Integer horizonSec,
            Double pipSize,
            List<ShadowBar> bars
    ) {}

    public record BackfillShadowResult(
            int candidatesFound,
            int updated,
            int skippedNoBars,
            List<String> warnings
    ) {}

    public record ReconcileRequest(
            String symbol,
            String liveSourceRefId,
            String backtestSourceRefId,
            Long magicNumber,
            Long fromUtcMs,
            Long toUtcMs,
            Integer toleranceSec
    ) {}

    public record ReconcilePair(
            String symbol,
            String direction,
            String liveSignalUid,
            String backtestSignalUid,
            long liveOpenTimeUtcMs,
            long backtestOpenTimeUtcMs,
            long timeDeltaMs,
            Double slippageDeltaPips,
            Double pnlDeltaUsd,
            Double rDelta
    ) {}

    public record ReconcileResponse(
            int toleranceSec,
            int liveCount,
            int backtestCount,
            int matchedCount,
            int liveOnlyCount,
            int backtestOnlyCount,
            double signalAlignmentRate,
            Double avgSlippageDeltaPips,
            Double p50SlippageDeltaPips,
            Double p95SlippageDeltaPips,
            Double avgPnlDeltaUsd,
            Double avgRDelta,
            List<ReconcilePair> matchedPairs,
            List<String> unmatchedLiveUids,
            List<String> unmatchedBacktestUids,
            String computedBy
    ) {}

    public record AiDiagnoseRequest(
            String symbol,
            String runMode,
            Long magicNumber,
            String signalAction,
            Long fromUtcMs,
            Long toUtcMs,
            String xFactor,
            String yFactor,
            String provider,
            String model,
            String profileId,
            String timeframe,
            String researchMode,
            String userPrompt,
            List<String> eaParamNames
    ) {
        public AiDiagnoseRequest(
                String symbol,
                String runMode,
                Long magicNumber,
                String signalAction,
                Long fromUtcMs,
                Long toUtcMs,
                String xFactor,
                String yFactor,
                String provider,
                String model) {
            this(symbol, runMode, magicNumber, signalAction, fromUtcMs, toUtcMs,
                    xFactor, yFactor, provider, model, null, null, null, null, null);
        }
    }

    public record FactorMiningRequest(
            String symbol,
            String runMode,
            Long magicNumber,
            Long fromUtcMs,
            Long toUtcMs,
            Integer quantileBins,
            Integer minBucketSamples,
            Double fdrAlpha,
            Integer maxRules
    ) {}

    public record DiagnosisRecord(
            String diagnosisId,
            String profileId,
            String symbol,
            Map<String, Object> queryFilter,
            String inputStatsSha256,
            int sampleCount,
            String provider,
            String model,
            String promptVersion,
            Map<String, Object> findings,
            List<Map<String, Object>> hypotheses,
            int tokenUsage,
            long latencyMs,
            String createdBy,
            long createdAtUtcMs,
            String researchMode,
            String userPrompt,
            String timeframe
    ) {
        public DiagnosisRecord(
                String diagnosisId,
                String profileId,
                String symbol,
                Map<String, Object> queryFilter,
                String inputStatsSha256,
                int sampleCount,
                String provider,
                String model,
                String promptVersion,
                Map<String, Object> findings,
                List<Map<String, Object>> hypotheses,
                int tokenUsage,
                long latencyMs,
                String createdBy,
                long createdAtUtcMs) {
            this(diagnosisId, profileId, symbol, queryFilter, inputStatsSha256, sampleCount,
                    provider, model, promptVersion, findings, hypotheses, tokenUsage, latencyMs,
                    createdBy, createdAtUtcMs, "AUTO", null, null);
        }
    }

    public record EaProfileRequest(
            String profileId,
            String eaName,
            String symbol,
            Long magicNumber,
            String baseMq5Path,
            List<String> coreFiles,
            List<String> evolvableSlots,
            Map<String, Object> paramBounds,
            String baseSetContent,
            String status,
            String coreManifestSha256,
            List<String> supportedTimeframes,
            String defaultTimeframe
    ) {
        public EaProfileRequest(
                String profileId,
                String eaName,
                String symbol,
                Long magicNumber,
                String baseMq5Path,
                List<String> coreFiles,
                List<String> evolvableSlots,
                Map<String, Object> paramBounds,
                String baseSetContent) {
            this(profileId, eaName, symbol, magicNumber, baseMq5Path,
                    coreFiles, evolvableSlots, paramBounds, baseSetContent, "ACTIVE", null, null, null);
        }

        public EaProfileRequest(
                String profileId,
                String eaName,
                String symbol,
                Long magicNumber,
                String baseMq5Path,
                List<String> coreFiles,
                List<String> evolvableSlots,
                Map<String, Object> paramBounds,
                String baseSetContent,
                String status) {
            this(profileId, eaName, symbol, magicNumber, baseMq5Path,
                    coreFiles, evolvableSlots, paramBounds, baseSetContent, status, null, null, null);
        }

        public EaProfileRequest(
                String profileId,
                String eaName,
                String symbol,
                Long magicNumber,
                String baseMq5Path,
                List<String> coreFiles,
                List<String> evolvableSlots,
                Map<String, Object> paramBounds,
                String baseSetContent,
                String status,
                String coreManifestSha256) {
            this(profileId, eaName, symbol, magicNumber, baseMq5Path,
                    coreFiles, evolvableSlots, paramBounds, baseSetContent, status, coreManifestSha256, null, null);
        }
    }

    public record EaProfileRecord(
            String profileId,
            String eaName,
            String symbol,
            Long magicNumber,
            String baseMq5Path,
            String coreManifestSha256,
            List<String> coreFiles,
            List<String> evolvableSlots,
            Map<String, Object> paramBounds,
            String baseSetContent,
            String baseSetSha256,
            String status,
            long createdAtUtcMs,
            long updatedAtUtcMs,
            String activeVersionId,
            List<String> supportedTimeframes,
            String defaultTimeframe
    ) {
        public EaProfileRecord(
                String profileId,
                String eaName,
                String symbol,
                Long magicNumber,
                String baseMq5Path,
                String coreManifestSha256,
                List<String> coreFiles,
                List<String> evolvableSlots,
                Map<String, Object> paramBounds,
                String baseSetContent,
                String baseSetSha256,
                String status,
                long createdAtUtcMs,
                long updatedAtUtcMs) {
            this(profileId, eaName, symbol, magicNumber, baseMq5Path, coreManifestSha256,
                    coreFiles, evolvableSlots, paramBounds, baseSetContent, baseSetSha256,
                    status, createdAtUtcMs, updatedAtUtcMs, null, List.of(), null);
        }

        public EaProfileRecord(
                String profileId,
                String eaName,
                String symbol,
                Long magicNumber,
                String baseMq5Path,
                String coreManifestSha256,
                List<String> coreFiles,
                List<String> evolvableSlots,
                Map<String, Object> paramBounds,
                String baseSetContent,
                String baseSetSha256,
                String status,
                long createdAtUtcMs,
                long updatedAtUtcMs,
                String activeVersionId) {
            this(profileId, eaName, symbol, magicNumber, baseMq5Path, coreManifestSha256,
                    coreFiles, evolvableSlots, paramBounds, baseSetContent, baseSetSha256,
                    status, createdAtUtcMs, updatedAtUtcMs, activeVersionId, List.of(), null);
        }
    }

    public record CreateStrategyVersionRequest(
            String eaName,
            String symbol,
            Long magicNumber,
            String baseMq5Path,
            List<String> coreFiles,
            List<String> evolvableSlots,
            Map<String, Object> paramBounds,
            String baseSetContent,
            String coreManifestSha256,
            String parentVersionId,
            String originTrialId,
            String changeReason,
            Boolean setAsActive,
            List<String> supportedTimeframes,
            String defaultTimeframe
    ) {
        public CreateStrategyVersionRequest(
                String eaName,
                String symbol,
                Long magicNumber,
                String baseMq5Path,
                List<String> coreFiles,
                List<String> evolvableSlots,
                Map<String, Object> paramBounds,
                String baseSetContent,
                String coreManifestSha256,
                String parentVersionId,
                String originTrialId,
                String changeReason,
                Boolean setAsActive) {
            this(eaName, symbol, magicNumber, baseMq5Path, coreFiles, evolvableSlots, paramBounds,
                    baseSetContent, coreManifestSha256, parentVersionId, originTrialId, changeReason,
                    setAsActive, null, null);
        }
    }

    public record StrategyVersionRecord(
            String versionId,
            String profileId,
            int versionNo,
            String parentVersionId,
            String originTrialId,
            String eaName,
            String symbol,
            Long magicNumber,
            String baseMq5Path,
            String coreManifestSha256,
            List<String> coreFiles,
            List<String> evolvableSlots,
            Map<String, Object> paramBounds,
            String baseSetContent,
            String baseSetSha256,
            String searchSpaceSha256,
            Map<String, Object> manifest,
            String manifestSha256,
            String contentFingerprint,
            String changeReason,
            boolean legacyUnverified,
            long createdAtUtcMs,
            List<String> supportedTimeframes,
            String defaultTimeframe
    ) {
        public StrategyVersionRecord(
                String versionId,
                String profileId,
                int versionNo,
                String parentVersionId,
                String originTrialId,
                String eaName,
                String symbol,
                Long magicNumber,
                String baseMq5Path,
                String coreManifestSha256,
                List<String> coreFiles,
                List<String> evolvableSlots,
                Map<String, Object> paramBounds,
                String baseSetContent,
                String baseSetSha256,
                String searchSpaceSha256,
                Map<String, Object> manifest,
                String manifestSha256,
                String contentFingerprint,
                String changeReason,
                boolean legacyUnverified,
                long createdAtUtcMs) {
            this(versionId, profileId, versionNo, parentVersionId, originTrialId, eaName, symbol,
                    magicNumber, baseMq5Path, coreManifestSha256, coreFiles, evolvableSlots, paramBounds,
                    baseSetContent, baseSetSha256, searchSpaceSha256, manifest, manifestSha256,
                    contentFingerprint, changeReason, legacyUnverified, createdAtUtcMs, List.of(), null);
        }
    }

    public record HarnessConfig(
            int minOosTrades,
            double minWfaProfitableFoldRatio,
            double minOosIsExpectancyRatio,
            double minStressPf,
            double minPlateauRetention,
            int maxMutatedParams,
            int maxGenerations,
            int earlyStopPatience,
            int maxTotalTokens,
            String defaultProvider,
            String defaultModel,
            Double trimTopFraction,
            Integer trimMinCount,
            Double maxCorrelationExisting,
            Integer minEmbargoSec,
            Integer maxWallTimeMin,
            Double slippageStressMultiplier,
            Double plateauPerturbRatio,
            Map<String, String> roleModels
    ) {
        public HarnessConfig(
                int minOosTrades,
                double minWfaProfitableFoldRatio,
                double minOosIsExpectancyRatio,
                double minStressPf,
                double minPlateauRetention,
                int maxMutatedParams,
                int maxGenerations,
                int earlyStopPatience,
                int maxTotalTokens,
                String defaultProvider,
                String defaultModel,
                Double trimTopFraction,
                Integer trimMinCount,
                Double maxCorrelationExisting,
                Integer minEmbargoSec,
                Integer maxWallTimeMin) {
            this(minOosTrades, minWfaProfitableFoldRatio, minOosIsExpectancyRatio, minStressPf, minPlateauRetention,
                    maxMutatedParams, maxGenerations, earlyStopPatience, maxTotalTokens, defaultProvider, defaultModel,
                    trimTopFraction, trimMinCount, maxCorrelationExisting, minEmbargoSec, maxWallTimeMin,
                    1.5, 0.10, Map.of());
        }

        public static HarnessConfig defaults() {
            return new HarnessConfig(
                    100, 0.60, 0.50, 1.15, 0.70,
                    3, 20, 5, 200_000, "auto", "",
                    0.02, 3, 0.70, 3600, 120,
                    1.5, 0.10, Map.of()
            );
        }
    }

    public record AlphaRsiHealth(
            boolean aiHarnessOnline,
            String aiHarnessStatus,
            String aiHarnessProvider,
            String aiHarnessModel,
            String aiHarnessError,
            boolean mt5WorkerOnline,
            String storageMode,
            int totalSnapshots,
            int totalProfiles,
            int runningCampaigns,
            int pendingApprovals,
            boolean holdoutIsolated,
            long checkedAtUtcMs,
            List<Map<String, Object>> configuredProviders,
            String currentRole
    ) {
        public AlphaRsiHealth(
                boolean aiHarnessOnline,
                String aiHarnessStatus,
                String aiHarnessProvider,
                String aiHarnessModel,
                String aiHarnessError,
                boolean mt5WorkerOnline,
                String storageMode,
                int totalSnapshots,
                int totalProfiles,
                int runningCampaigns,
                int pendingApprovals,
                boolean holdoutIsolated,
                long checkedAtUtcMs,
                List<Map<String, Object>> configuredProviders) {
            this(aiHarnessOnline, aiHarnessStatus, aiHarnessProvider, aiHarnessModel, aiHarnessError,
                    mt5WorkerOnline, storageMode, totalSnapshots, totalProfiles, runningCampaigns,
                    pendingApprovals, holdoutIsolated, checkedAtUtcMs, configuredProviders, "ADMIN");
        }
    }

    public record CreateCampaignRequest(
            String campaignName,
            String profileId,
            String seedDiagnosisId,
            String symbol,
            String evolutionLevel,
            String datasetRole,
            long trainStartUtcMs,
            long trainEndUtcMs,
            long validStartUtcMs,
            long validEndUtcMs,
            Integer wfaFolds,
            Integer maxGenerations,
            Map<String, Object> budgetConfig,
            Integer embargoSec,
            String datasetVersionSha256,
            String regimeFilter,
            Boolean autoStart,
            String strategyVersionId,
            String timeframe,
            List<String> targetParamKeys,
            Map<String, Object> paramBoundsOverride,
            String researchPrompt,
            String researchMode
    ) {
        public CreateCampaignRequest(
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                Integer wfaFolds,
                Integer maxGenerations,
                Map<String, Object> budgetConfig) {
            this(campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs,
                    wfaFolds, maxGenerations, budgetConfig, null, null, null, false, null,
                    null, null, null, null, null);
        }

        public CreateCampaignRequest(
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                Integer wfaFolds,
                Integer maxGenerations,
                Map<String, Object> budgetConfig,
                Integer embargoSec) {
            this(campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs,
                    wfaFolds, maxGenerations, budgetConfig, embargoSec, null, null, false, null,
                    null, null, null, null, null);
        }

        public CreateCampaignRequest(
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                Integer wfaFolds,
                Integer maxGenerations,
                Map<String, Object> budgetConfig,
                Integer embargoSec,
                String datasetVersionSha256,
                String regimeFilter) {
            this(campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs,
                    wfaFolds, maxGenerations, budgetConfig, embargoSec, datasetVersionSha256, regimeFilter, false, null,
                    null, null, null, null, null);
        }

        public CreateCampaignRequest(
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                Integer wfaFolds,
                Integer maxGenerations,
                Map<String, Object> budgetConfig,
                Integer embargoSec,
                String datasetVersionSha256,
                String regimeFilter,
                Boolean autoStart) {
            this(campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs,
                    wfaFolds, maxGenerations, budgetConfig, embargoSec, datasetVersionSha256, regimeFilter, autoStart, null,
                    null, null, null, null, null);
        }

        public CreateCampaignRequest(
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                Integer wfaFolds,
                Integer maxGenerations,
                Map<String, Object> budgetConfig,
                Integer embargoSec,
                String datasetVersionSha256,
                String regimeFilter,
                Boolean autoStart,
                String strategyVersionId) {
            this(campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs,
                    wfaFolds, maxGenerations, budgetConfig, embargoSec, datasetVersionSha256, regimeFilter, autoStart,
                    strategyVersionId, null, null, null, null, null);
        }
    }

    public record CampaignRecord(
            String campaignId,
            String campaignName,
            String profileId,
            String seedDiagnosisId,
            String symbol,
            String evolutionLevel,
            String datasetRole,
            long trainStartUtcMs,
            long trainEndUtcMs,
            long validStartUtcMs,
            long validEndUtcMs,
            int embargoSec,
            int wfaFolds,
            Map<String, Object> harnessPolicy,
            Map<String, Object> budgetConfig,
            int maxGenerations,
            int currentGeneration,
            int totalTrialsN,
            long tokenUsageTotal,
            String bestTrialId,
            Double bestFitnessScore,
            String status,
            String stopReason,
            String createdBy,
            long createdAtUtcMs,
            long updatedAtUtcMs,
            String datasetVersionSha256,
            String regimeFilter,
            String activeMt5JobId,
            String strategyVersionId,
            Map<String, Object> frozenProfileSnapshot,
            String manifestSha256,
            String baseSetSha256,
            String searchSpaceSha256,
            String policySha256,
            boolean legacyUnverified,
            String timeframe,
            List<String> targetParamKeys,
            String researchPrompt,
            String researchMode
    ) {
        public CampaignRecord(
                String campaignId,
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                int embargoSec,
                int wfaFolds,
                Map<String, Object> harnessPolicy,
                Map<String, Object> budgetConfig,
                int maxGenerations,
                int currentGeneration,
                int totalTrialsN,
                long tokenUsageTotal,
                String bestTrialId,
                Double bestFitnessScore,
                String status,
                String stopReason,
                String createdBy,
                long createdAtUtcMs,
                long updatedAtUtcMs) {
            this(campaignId, campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs, embargoSec, wfaFolds,
                    harnessPolicy, budgetConfig, maxGenerations, currentGeneration, totalTrialsN, tokenUsageTotal,
                    bestTrialId, bestFitnessScore, status, stopReason, createdBy, createdAtUtcMs, updatedAtUtcMs,
                    null, null, null, null, null, null, null, null, null, false, null, List.of(), null, "AUTO");
        }

        public CampaignRecord(
                String campaignId,
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                int embargoSec,
                int wfaFolds,
                Map<String, Object> harnessPolicy,
                Map<String, Object> budgetConfig,
                int maxGenerations,
                int currentGeneration,
                int totalTrialsN,
                long tokenUsageTotal,
                String bestTrialId,
                Double bestFitnessScore,
                String status,
                String stopReason,
                String createdBy,
                long createdAtUtcMs,
                long updatedAtUtcMs,
                String datasetVersionSha256,
                String regimeFilter) {
            this(campaignId, campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs, embargoSec, wfaFolds,
                    harnessPolicy, budgetConfig, maxGenerations, currentGeneration, totalTrialsN, tokenUsageTotal,
                    bestTrialId, bestFitnessScore, status, stopReason, createdBy, createdAtUtcMs, updatedAtUtcMs,
                    datasetVersionSha256, regimeFilter, null, null, null, null, null, null, null, false,
                    null, List.of(), null, "AUTO");
        }

        public CampaignRecord(
                String campaignId,
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                int embargoSec,
                int wfaFolds,
                Map<String, Object> harnessPolicy,
                Map<String, Object> budgetConfig,
                int maxGenerations,
                int currentGeneration,
                int totalTrialsN,
                long tokenUsageTotal,
                String bestTrialId,
                Double bestFitnessScore,
                String status,
                String stopReason,
                String createdBy,
                long createdAtUtcMs,
                long updatedAtUtcMs,
                String datasetVersionSha256,
                String regimeFilter,
                String activeMt5JobId) {
            this(campaignId, campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs, embargoSec, wfaFolds,
                    harnessPolicy, budgetConfig, maxGenerations, currentGeneration, totalTrialsN, tokenUsageTotal,
                    bestTrialId, bestFitnessScore, status, stopReason, createdBy, createdAtUtcMs, updatedAtUtcMs,
                    datasetVersionSha256, regimeFilter, activeMt5JobId,
                    null, null, null, null, null, null, false, null, List.of(), null, "AUTO");
        }

        public CampaignRecord(
                String campaignId,
                String campaignName,
                String profileId,
                String seedDiagnosisId,
                String symbol,
                String evolutionLevel,
                String datasetRole,
                long trainStartUtcMs,
                long trainEndUtcMs,
                long validStartUtcMs,
                long validEndUtcMs,
                int embargoSec,
                int wfaFolds,
                Map<String, Object> harnessPolicy,
                Map<String, Object> budgetConfig,
                int maxGenerations,
                int currentGeneration,
                int totalTrialsN,
                long tokenUsageTotal,
                String bestTrialId,
                Double bestFitnessScore,
                String status,
                String stopReason,
                String createdBy,
                long createdAtUtcMs,
                long updatedAtUtcMs,
                String datasetVersionSha256,
                String regimeFilter,
                String activeMt5JobId,
                String strategyVersionId,
                Map<String, Object> frozenProfileSnapshot,
                String manifestSha256,
                String baseSetSha256,
                String searchSpaceSha256,
                String policySha256,
                boolean legacyUnverified) {
            this(campaignId, campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs, embargoSec, wfaFolds,
                    harnessPolicy, budgetConfig, maxGenerations, currentGeneration, totalTrialsN, tokenUsageTotal,
                    bestTrialId, bestFitnessScore, status, stopReason, createdBy, createdAtUtcMs, updatedAtUtcMs,
                    datasetVersionSha256, regimeFilter, activeMt5JobId, strategyVersionId, frozenProfileSnapshot,
                    manifestSha256, baseSetSha256, searchSpaceSha256, policySha256, legacyUnverified,
                    null, List.of(), null, "AUTO");
        }

        public CampaignRecord withRuntimeState(
                int nextGen,
                int nextTrialsN,
                long nextTokenUsage,
                String nextBestTrialId,
                Double nextBestFitnessScore,
                String nextStatus,
                String nextStopReason,
                long nextUpdatedAtUtcMs,
                String nextActiveMt5JobId) {
            return new CampaignRecord(
                    campaignId, campaignName, profileId, seedDiagnosisId, symbol, evolutionLevel, datasetRole,
                    trainStartUtcMs, trainEndUtcMs, validStartUtcMs, validEndUtcMs, embargoSec, wfaFolds,
                    harnessPolicy, budgetConfig, maxGenerations, nextGen, nextTrialsN, nextTokenUsage,
                    nextBestTrialId, nextBestFitnessScore, nextStatus, nextStopReason, createdBy,
                    createdAtUtcMs, nextUpdatedAtUtcMs, datasetVersionSha256, regimeFilter, nextActiveMt5JobId,
                    strategyVersionId, frozenProfileSnapshot, manifestSha256, baseSetSha256,
                    searchSpaceSha256, policySha256, legacyUnverified,
                    timeframe, targetParamKeys, researchPrompt, researchMode
            );
        }
    }

    public record CampaignControlResponse(
            String campaignId,
            String status,
            String message,
            long updatedAtUtcMs
    ) {}

    public record MonteCarloRequest(
            List<Double> oosTradeReturnsPct,
            Integer iterations,
            Integer blockSize,
            Double missedFillProb,
            Double dailyLossLimitPct,
            Double baseRiskPerTradePct,
            Double targetDd99Pct,
            Integer approxTradesPerDay,
            Integer seed
    ) {}

    public record MonteCarloResponse(
            int iterations,
            int sampleTrades,
            int blockSize,
            double missedFillProb,
            double dd50Pct,
            double dd95Pct,
            double dd99Pct,
            double maxDdPct,
            double dailyLossBreachProb,
            double probProfitable,
            double recommendedRiskPerTradePct,
            String computedBy
    ) {}

    public record HoldoutSlotRecord(
            String holdoutSlotId,
            String symbol,
            long windowStartUtcMs,
            long windowEndUtcMs,
            String datasetSha256,
            String status,
            String consumedByPromotionId,
            Long consumedAtUtcMs,
            long createdAtUtcMs
    ) {}

    public record CreateHoldoutSlotRequest(
            String symbol,
            long windowStartUtcMs,
            long windowEndUtcMs,
            String datasetSha256
    ) {}

    public record ConsumeHoldoutSlotRequest(
            String promotionId
    ) {}

    public record DriftSnapshotRecord(
            String driftId,
            String promotionId,
            String accountId,
            String runMode,
            int windowTrades,
            double psiScore,
            double cusumStat,
            double liveExpectancyR,
            double oosBaselineExpectancyR,
            double slippageOverrunRatio,
            String driftState,
            long evaluatedAtUtcMs
    ) {}

    public record EvaluateDriftRequest(
            String promotionId,
            String accountId,
            String runMode,
            double oosBaselineExpectancyR,
            List<Double> liveRMultiples,
            List<Double> baselineFeatureValues,
            List<Double> liveFeatureValues,
            Double expectedSlippagePips,
            Double liveAvgSlippagePips
    ) {}

    public record StepCampaignRequest(
            String parentTrialId,
            String slotSourceToAudit,
            String mt5JobId,
            int oosTrades,
            double isExpectancy,
            double oosExpectancy,
            double wfaProfitableFoldRatio,
            double stressExpectancy,
            double stressPf,
            double centerFitness,
            double plateauNeighborAvgFitness,
            boolean plateauHasCliffLoss,
            double oosCalmar,
            double oosPf,
            Double ddPenalty,
            List<Double> oosTradeReturns,
            Double maxCorrExisting,
            Boolean skipPlateau,
            Map<String, Object> hypothesis
    ) {}

    public record TesterReceiptRequest(
            String jobId,
            String trialId,
            String parentTrialId,
            String artifactSha256,
            String coreManifestSha256,
            String reportSha256,
            boolean compilePassed,
            String compileLog,
            Integer wfaFoldCount,
            int oosTrades,
            double isExpectancy,
            double oosExpectancy,
            double wfaProfitableFoldRatio,
            double stressExpectancy,
            double stressPf,
            double centerFitness,
            double plateauNeighborAvgFitness,
            boolean plateauHasCliffLoss,
            double oosCalmar,
            double oosPf,
            Double ddPenalty,
            List<Double> oosTradeReturns,
            Double maxCorrExisting,
            Boolean skipPlateau,
            Map<String, Object> hypothesis,
            String oosSnapshotCsv,
            Boolean causalCheckPassed,
            Map<String, Object> stageTimingsMs
    ) {
        public TesterReceiptRequest(
                String jobId,
                String trialId,
                String parentTrialId,
                String artifactSha256,
                String coreManifestSha256,
                String reportSha256,
                boolean compilePassed,
                String compileLog,
                Integer wfaFoldCount,
                int oosTrades,
                double isExpectancy,
                double oosExpectancy,
                double wfaProfitableFoldRatio,
                double stressExpectancy,
                double stressPf,
                double centerFitness,
                double plateauNeighborAvgFitness,
                boolean plateauHasCliffLoss,
                double oosCalmar,
                double oosPf,
                Double ddPenalty,
                List<Double> oosTradeReturns,
                Double maxCorrExisting,
                Boolean skipPlateau,
                Map<String, Object> hypothesis) {
            this(jobId, trialId, parentTrialId, artifactSha256, coreManifestSha256, reportSha256,
                    compilePassed, compileLog, wfaFoldCount, oosTrades, isExpectancy, oosExpectancy,
                    wfaProfitableFoldRatio, stressExpectancy, stressPf, centerFitness,
                    plateauNeighborAvgFitness, plateauHasCliffLoss, oosCalmar, oosPf, ddPenalty,
                    oosTradeReturns, maxCorrExisting, skipPlateau, hypothesis, null, null, null);
        }

        public TesterReceiptRequest(
                String jobId,
                String trialId,
                String parentTrialId,
                String artifactSha256,
                String coreManifestSha256,
                String reportSha256,
                boolean compilePassed,
                String compileLog,
                Integer wfaFoldCount,
                int oosTrades,
                double isExpectancy,
                double oosExpectancy,
                double wfaProfitableFoldRatio,
                double stressExpectancy,
                double stressPf,
                double centerFitness,
                double plateauNeighborAvgFitness,
                boolean plateauHasCliffLoss,
                double oosCalmar,
                double oosPf,
                Double ddPenalty,
                List<Double> oosTradeReturns,
                Double maxCorrExisting,
                Boolean skipPlateau,
                Map<String, Object> hypothesis,
                String oosSnapshotCsv) {
            this(jobId, trialId, parentTrialId, artifactSha256, coreManifestSha256, reportSha256,
                    compilePassed, compileLog, wfaFoldCount, oosTrades, isExpectancy, oosExpectancy,
                    wfaProfitableFoldRatio, stressExpectancy, stressPf, centerFitness,
                    plateauNeighborAvgFitness, plateauHasCliffLoss, oosCalmar, oosPf, ddPenalty,
                    oosTradeReturns, maxCorrExisting, skipPlateau, hypothesis, oosSnapshotCsv, null, null);
        }

        public TesterReceiptRequest(
                String jobId,
                String trialId,
                String parentTrialId,
                String artifactSha256,
                String coreManifestSha256,
                String reportSha256,
                boolean compilePassed,
                String compileLog,
                Integer wfaFoldCount,
                int oosTrades,
                double isExpectancy,
                double oosExpectancy,
                double wfaProfitableFoldRatio,
                double stressExpectancy,
                double stressPf,
                double centerFitness,
                double plateauNeighborAvgFitness,
                boolean plateauHasCliffLoss,
                double oosCalmar,
                double oosPf,
                Double ddPenalty,
                List<Double> oosTradeReturns,
                Double maxCorrExisting,
                Boolean skipPlateau,
                Map<String, Object> hypothesis,
                String oosSnapshotCsv,
                Boolean causalCheckPassed) {
            this(jobId, trialId, parentTrialId, artifactSha256, coreManifestSha256, reportSha256,
                    compilePassed, compileLog, wfaFoldCount, oosTrades, isExpectancy, oosExpectancy,
                    wfaProfitableFoldRatio, stressExpectancy, stressPf, centerFitness,
                    plateauNeighborAvgFitness, plateauHasCliffLoss, oosCalmar, oosPf, ddPenalty,
                    oosTradeReturns, maxCorrExisting, skipPlateau, hypothesis, oosSnapshotCsv, causalCheckPassed, null);
        }
    }

    public record PendingDispatchRecord(
            String mt5JobId,
            String campaignId,
            String parentTrialId,
            Map<String, Object> hypothesis,
            String mutationDiffText,
            Map<String, Object> mutatedParams,
            String artifactContent,
            String slotRelPath,
            String llmTraceSha256,
            int tokenUsage,
            long createdAtUtcMs,
            String strategyVersionId,
            String manifestSha256,
            String expectedArtifactSha256
    ) {
        public PendingDispatchRecord(
                String mt5JobId,
                String campaignId,
                String parentTrialId,
                Map<String, Object> hypothesis,
                String mutationDiffText,
                Map<String, Object> mutatedParams,
                String artifactContent,
                String slotRelPath,
                String llmTraceSha256,
                int tokenUsage,
                long createdAtUtcMs) {
            this(mt5JobId, campaignId, parentTrialId, hypothesis, mutationDiffText, mutatedParams,
                    artifactContent, slotRelPath, llmTraceSha256, tokenUsage, createdAtUtcMs,
                    null, null, null);
        }
    }

    public record TesterReceiptResponse(
            TrialRecord trial,
            String campaignStatus,
            boolean autoAdvancedNextGen
    ) {}

    public record ExportBundleManifest(
            String promotionId,
            String trialId,
            String profileId,
            String symbol,
            String stage,
            String holdoutPreregId,
            String coreManifestSha256,
            String baseSetSha256,
            String exportBundleSha256,
            boolean autoLiveDeployAllowed,
            long generatedAtUtcMs,
            String generatedBy,
            String manifestJson
    ) {}


    public record TrialRecord(
            String trialId,
            String campaignId,
            int generation,
            int trialSeqNo,
            String parentTrialId,
            Map<String, Object> hypothesis,
            String mutationType,
            String mutationDiffText,
            String artifactSha256,
            String artifactRelPath,
            boolean guardrailPassed,
            Map<String, Object> guardrailReport,
            String criticVerdict,
            String criticReason,
            Boolean compilePassed,
            int compileRetries,
            String mt5JobId,
            Map<String, Object> isMetrics,
            Map<String, Object> oosMetrics,
            Map<String, Object> stressMetrics,
            Map<String, Object> plateauMetrics,
            Map<String, Object> gatesVerdict,
            Double fitnessScore,
            Double deflatedPenalty,
            String finalVerdict,
            String rejectCode,
            String rejectDetail,
            String llmTraceSha256,
            int tokenUsage,
            long durationMs,
            long createdAtUtcMs,
            Map<String, Object> mutatedParams,
            String artifactContent,
            String slotRelPath,
            String strategyVersionId,
            String manifestSha256
    ) {
        public TrialRecord(
                String trialId,
                String campaignId,
                int generation,
                int trialSeqNo,
                String parentTrialId,
                Map<String, Object> hypothesis,
                String mutationType,
                String mutationDiffText,
                String artifactSha256,
                String artifactRelPath,
                boolean guardrailPassed,
                Map<String, Object> guardrailReport,
                String criticVerdict,
                String criticReason,
                Boolean compilePassed,
                int compileRetries,
                String mt5JobId,
                Map<String, Object> isMetrics,
                Map<String, Object> oosMetrics,
                Map<String, Object> stressMetrics,
                Map<String, Object> plateauMetrics,
                Map<String, Object> gatesVerdict,
                Double fitnessScore,
                Double deflatedPenalty,
                String finalVerdict,
                String rejectCode,
                String rejectDetail,
                String llmTraceSha256,
                int tokenUsage,
                long durationMs,
                long createdAtUtcMs) {
            this(trialId, campaignId, generation, trialSeqNo, parentTrialId, hypothesis, mutationType,
                    mutationDiffText, artifactSha256, artifactRelPath, guardrailPassed, guardrailReport,
                    criticVerdict, criticReason, compilePassed, compileRetries, mt5JobId, isMetrics, oosMetrics,
                    stressMetrics, plateauMetrics, gatesVerdict, fitnessScore, deflatedPenalty, finalVerdict,
                    rejectCode, rejectDetail, llmTraceSha256, tokenUsage, durationMs, createdAtUtcMs,
                    Map.of(), null, null, null, null);
        }

        public TrialRecord(
                String trialId,
                String campaignId,
                int generation,
                int trialSeqNo,
                String parentTrialId,
                Map<String, Object> hypothesis,
                String mutationType,
                String mutationDiffText,
                String artifactSha256,
                String artifactRelPath,
                boolean guardrailPassed,
                Map<String, Object> guardrailReport,
                String criticVerdict,
                String criticReason,
                Boolean compilePassed,
                int compileRetries,
                String mt5JobId,
                Map<String, Object> isMetrics,
                Map<String, Object> oosMetrics,
                Map<String, Object> stressMetrics,
                Map<String, Object> plateauMetrics,
                Map<String, Object> gatesVerdict,
                Double fitnessScore,
                Double deflatedPenalty,
                String finalVerdict,
                String rejectCode,
                String rejectDetail,
                String llmTraceSha256,
                int tokenUsage,
                long durationMs,
                long createdAtUtcMs,
                Map<String, Object> mutatedParams,
                String artifactContent,
                String slotRelPath) {
            this(trialId, campaignId, generation, trialSeqNo, parentTrialId, hypothesis, mutationType,
                    mutationDiffText, artifactSha256, artifactRelPath, guardrailPassed, guardrailReport,
                    criticVerdict, criticReason, compilePassed, compileRetries, mt5JobId, isMetrics, oosMetrics,
                    stressMetrics, plateauMetrics, gatesVerdict, fitnessScore, deflatedPenalty, finalVerdict,
                    rejectCode, rejectDetail, llmTraceSha256, tokenUsage, durationMs, createdAtUtcMs,
                    mutatedParams, artifactContent, slotRelPath, null, null);
        }
    }

    public record EvolutionMemoryRecord(
            String memoryId,
            String campaignId,
            String trialId,
            String symbol,
            String lessonType,
            List<String> factorTags,
            String summaryText,
            String actionableRule,
            double confidence,
            long createdAtUtcMs
    ) {}

    public record CandidatePromotionRecord(
            String promotionId,
            String trialId,
            String profileId,
            String symbol,
            String stage,
            String holdoutPreregId,
            Boolean holdoutPass,
            Map<String, Object> holdoutSummary,
            String demoAccountId,
            Long demoStartUtcMs,
            int demoTradesCount,
            String exportBundleSha256,
            String reviewerNote,
            String approvedBy,
            Long approvedAtUtcMs,
            long createdAtUtcMs,
            long updatedAtUtcMs,
            String holdoutSlotId,
            String exportManifestJson,
            String strategyVersionId
    ) {
        public CandidatePromotionRecord(
                String promotionId,
                String trialId,
                String profileId,
                String symbol,
                String stage,
                String holdoutPreregId,
                Boolean holdoutPass,
                Map<String, Object> holdoutSummary,
                String demoAccountId,
                Long demoStartUtcMs,
                int demoTradesCount,
                String exportBundleSha256,
                String reviewerNote,
                String approvedBy,
                Long approvedAtUtcMs,
                long createdAtUtcMs,
                long updatedAtUtcMs) {
            this(promotionId, trialId, profileId, symbol, stage, holdoutPreregId, holdoutPass, holdoutSummary,
                    demoAccountId, demoStartUtcMs, demoTradesCount, exportBundleSha256, reviewerNote,
                    approvedBy, approvedAtUtcMs, createdAtUtcMs, updatedAtUtcMs, null, null, null);
        }

        public CandidatePromotionRecord(
                String promotionId,
                String trialId,
                String profileId,
                String symbol,
                String stage,
                String holdoutPreregId,
                Boolean holdoutPass,
                Map<String, Object> holdoutSummary,
                String demoAccountId,
                Long demoStartUtcMs,
                int demoTradesCount,
                String exportBundleSha256,
                String reviewerNote,
                String approvedBy,
                Long approvedAtUtcMs,
                long createdAtUtcMs,
                long updatedAtUtcMs,
                String holdoutSlotId,
                String exportManifestJson) {
            this(promotionId, trialId, profileId, symbol, stage, holdoutPreregId, holdoutPass, holdoutSummary,
                    demoAccountId, demoStartUtcMs, demoTradesCount, exportBundleSha256, reviewerNote,
                    approvedBy, approvedAtUtcMs, createdAtUtcMs, updatedAtUtcMs, holdoutSlotId, exportManifestJson, null);
        }
    }

    public record TransitionCandidateRequest(
            String targetStage,
            String holdoutPreregId,
            Boolean holdoutPass,
            Map<String, Object> holdoutSummary,
            String demoAccountId,
            Integer demoTradesCount,
            String exportBundleSha256,
            String reviewerNote,
            String holdoutSlotId,
            String holdoutReportSha256,
            Long demoStartUtcMs
    ) {
        public TransitionCandidateRequest(
                String targetStage,
                String holdoutPreregId,
                Boolean holdoutPass,
                Map<String, Object> holdoutSummary,
                String demoAccountId,
                Integer demoTradesCount,
                String exportBundleSha256,
                String reviewerNote) {
            this(targetStage, holdoutPreregId, holdoutPass, holdoutSummary, demoAccountId,
                    demoTradesCount, exportBundleSha256, reviewerNote, null, null, null);
        }
    }
}
