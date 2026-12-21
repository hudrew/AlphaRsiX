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
            String computedBy
    ) {}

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
            String model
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
            long createdAtUtcMs
    ) {}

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
            String status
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
                    coreFiles, evolvableSlots, paramBounds, baseSetContent, "ACTIVE");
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
            long updatedAtUtcMs
    ) {}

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
            Integer maxWallTimeMin
    ) {
        public static HarnessConfig defaults() {
            return new HarnessConfig(
                    100, 0.60, 0.50, 1.15, 0.70,
                    3, 20, 5, 200_000, "auto", "",
                    0.02, 3, 0.70, 3600, 120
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
            List<Map<String, Object>> configuredProviders
    ) {}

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
            Integer embargoSec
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
                    wfaFolds, maxGenerations, budgetConfig, null);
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
            long updatedAtUtcMs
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
            long createdAtUtcMs
    ) {}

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
            long updatedAtUtcMs
    ) {}

    public record TransitionCandidateRequest(
            String targetStage,
            String holdoutPreregId,
            Boolean holdoutPass,
            Map<String, Object> holdoutSummary,
            String demoAccountId,
            Integer demoTradesCount,
            String exportBundleSha256,
            String reviewerNote
    ) {}
}
