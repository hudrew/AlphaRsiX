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
            String baseSetContent
    ) {}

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
            String defaultModel
    ) {}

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
            long checkedAtUtcMs
    ) {}
}
