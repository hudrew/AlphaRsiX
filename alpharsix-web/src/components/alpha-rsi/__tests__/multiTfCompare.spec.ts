import { describe, expect, it } from 'vitest';
import type { CampaignRecord } from '@/types/alphaRsi';
import { buildMultiTfComparisonRows } from '../multiTfCompare';

function makeCampaign(overrides: Partial<CampaignRecord>): CampaignRecord {
  return {
    campaignId: 'camp-1',
    campaignName: 'XAUUSD M15',
    profileId: 'prof-1',
    seedDiagnosisId: null,
    symbol: 'XAUUSD.s',
    evolutionLevel: 'L1_SET',
    datasetRole: 'TRAIN_VALID',
    trainStartUtcMs: 1_700_000_000_000,
    trainEndUtcMs: 1_701_000_000_000,
    validStartUtcMs: 1_701_010_000_000,
    validEndUtcMs: 1_702_000_000_000,
    embargoSec: 3600,
    wfaFolds: 3,
    harnessPolicy: {},
    budgetConfig: {},
    maxGenerations: 10,
    currentGeneration: 3,
    totalTrialsN: 3,
    tokenUsageTotal: 0,
    bestTrialId: 't-1',
    bestFitnessScore: 0.42,
    status: 'COMPLETED',
    stopReason: null,
    createdBy: 'admin',
    createdAtUtcMs: 1_702_000_000_000,
    updatedAtUtcMs: 1_702_000_000_000,
    strategyVersionId: 'ver-alpha-001',
    legacyUnverified: false,
    timeframe: 'M15',
    targetParamKeys: ['InpFastPeriod', 'InpSlowPeriod'],
    ...overrides
  };
}

describe('buildMultiTfComparisonRows', () => {
  it('groups same strategyVersionId across timeframes in canonical order and marks positive top fitness', () => {
    const cH1 = makeCampaign({ campaignId: 'camp-h1', campaignName: 'H1', timeframe: 'H1', bestFitnessScore: 0.61 });
    const cM5 = makeCampaign({ campaignId: 'camp-m5', campaignName: 'M5', timeframe: 'M5', bestFitnessScore: 0.35 });
    const cM15 = makeCampaign({ campaignId: 'camp-m15', campaignName: 'M15', timeframe: 'M15', bestFitnessScore: 0.84 });
    const otherVersion = makeCampaign({
      campaignId: 'camp-v2',
      strategyVersionId: 'ver-alpha-002',
      timeframe: 'H4',
      bestFitnessScore: 0.99
    });
    const legacy = makeCampaign({
      campaignId: 'camp-legacy',
      legacyUnverified: true,
      timeframe: 'M1',
      bestFitnessScore: 1.5
    });

    const rows = buildMultiTfComparisonRows([cH1, cM5, cM15, otherVersion, legacy], cM5);
    expect(rows.map((r) => r.timeframe)).toEqual(['M5', 'M15', 'H1']);
    expect(rows.find((r) => r.campaignId === 'camp-m5')?.isSelected).toBe(true);
    expect(rows.find((r) => r.campaignId === 'camp-m15')?.isTopFitnessInGroup).toBe(true);
    expect(rows.find((r) => r.campaignId === 'camp-h1')?.isTopFitnessInGroup).toBe(false);
  });

  it('returns empty when fewer than 2 timeframes exist or selected campaign is legacy', () => {
    const single = makeCampaign({ campaignId: 'camp-m15', timeframe: 'M15' });
    const dupSameTf = makeCampaign({ campaignId: 'camp-m15-b', timeframe: 'M15', updatedAtUtcMs: 1_702_100_000_000 });
    expect(buildMultiTfComparisonRows([single, dupSameTf], single)).toEqual([]);

    const legacy = makeCampaign({ campaignId: 'camp-leg', legacyUnverified: true, timeframe: 'M5' });
    expect(buildMultiTfComparisonRows([single, legacy], legacy)).toEqual([]);
  });

  it('never marks non-positive or null fitness as top in group', () => {
    const a = makeCampaign({ campaignId: 'camp-m5', timeframe: 'M5', bestFitnessScore: -0.2 });
    const b = makeCampaign({ campaignId: 'camp-m15', timeframe: 'M15', bestFitnessScore: null });
    const rows = buildMultiTfComparisonRows([a, b], a);
    expect(rows).toHaveLength(2);
    expect(rows.every((r) => !r.isTopFitnessInGroup)).toBe(true);
  });
});
