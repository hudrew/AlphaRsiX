import type { CampaignRecord } from '@/types/alphaRsi';

export const CANONICAL_TIMEFRAMES = ['M1', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1'] as const;

export interface MultiTfComparisonRow {
  campaignId: string;
  campaignName: string;
  timeframe: string;
  symbol: string;
  evolutionLevel: string;
  status: string;
  currentGeneration: number;
  maxGenerations: number;
  totalTrialsN: number;
  bestFitnessScore: number | null;
  bestTrialId: string | null;
  targetParamCount: number;
  wfaFolds: number;
  isSelected: boolean;
  isTopFitnessInGroup: boolean;
}

function tfRank(tf: string): number {
  const idx = CANONICAL_TIMEFRAMES.indexOf(tf as (typeof CANONICAL_TIMEFRAMES)[number]);
  return idx >= 0 ? idx : CANONICAL_TIMEFRAMES.length + 1;
}

function normalizeTf(tf: string | null | undefined): string {
  const clean = (tf ?? '').trim().toUpperCase();
  return clean || 'M15';
}

/**
 * Group sibling campaigns of the same frozen strategy version across multiple timeframes
 * for side-by-side TRAIN_VALID comparison.
 *
 * Redline discipline:
 * - Never mixes different strategyVersionIds or legacyUnverified records with verified versions.
 * - Returns an empty list unless at least 2 distinct timeframes exist in the sibling group.
 * - Marks isTopFitnessInGroup strictly for finite positive fitness scores (never implies live profit).
 */
export function buildMultiTfComparisonRows(
  campaigns: CampaignRecord[],
  selectedCampaign: CampaignRecord | null | undefined
): MultiTfComparisonRow[] {
  if (!selectedCampaign || selectedCampaign.legacyUnverified) {
    return [];
  }
  const versionId = (selectedCampaign.strategyVersionId ?? '').trim();
  if (!versionId) {
    return [];
  }

  const siblings = campaigns.filter(
    (c) =>
      !c.legacyUnverified &&
      (c.strategyVersionId ?? '').trim() === versionId &&
      c.symbol === selectedCampaign.symbol &&
      c.evolutionLevel === selectedCampaign.evolutionLevel
  );

  const distinctTfs = new Set(siblings.map((c) => normalizeTf(c.timeframe)));
  if (distinctTfs.size < 2) {
    return [];
  }

  // Keep the most recently updated campaign per timeframe (or the selected one if tied on timeframe)
  const byTf = new Map<string, CampaignRecord>();
  for (const c of siblings) {
    const tf = normalizeTf(c.timeframe);
    const prev = byTf.get(tf);
    if (!prev) {
      byTf.set(tf, c);
      continue;
    }
    if (c.campaignId === selectedCampaign.campaignId) {
      byTf.set(tf, c);
    } else if (prev.campaignId !== selectedCampaign.campaignId && c.updatedAtUtcMs > prev.updatedAtUtcMs) {
      byTf.set(tf, c);
    }
  }

  const ordered = Array.from(byTf.values()).sort(
    (a, b) => tfRank(normalizeTf(a.timeframe)) - tfRank(normalizeTf(b.timeframe))
  );

  let topFitness = 0;
  let topCampaignId: string | null = null;
  for (const c of ordered) {
    if (typeof c.bestFitnessScore === 'number' && Number.isFinite(c.bestFitnessScore) && c.bestFitnessScore > topFitness) {
      topFitness = c.bestFitnessScore;
      topCampaignId = c.campaignId;
    }
  }

  return ordered.map((c) => ({
    campaignId: c.campaignId,
    campaignName: c.campaignName,
    timeframe: normalizeTf(c.timeframe),
    symbol: c.symbol,
    evolutionLevel: c.evolutionLevel,
    status: c.status,
    currentGeneration: c.currentGeneration,
    maxGenerations: c.maxGenerations,
    totalTrialsN: c.totalTrialsN,
    bestFitnessScore:
      typeof c.bestFitnessScore === 'number' && Number.isFinite(c.bestFitnessScore) ? c.bestFitnessScore : null,
    bestTrialId: c.bestTrialId,
    targetParamCount: Array.isArray(c.targetParamKeys) ? c.targetParamKeys.length : 0,
    wfaFolds: c.wfaFolds,
    isSelected: c.campaignId === selectedCampaign.campaignId,
    isTopFitnessInGroup: topCampaignId !== null && c.campaignId === topCampaignId
  }));
}
