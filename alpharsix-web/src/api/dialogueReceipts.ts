import { downloadTextFile } from './client';
import type { DialogueCard, DialogueRun } from './dialogueResearch';

export const demoRuleFields = [
  ['symbol', '品种'], ['observationSeconds', '观察窗（秒）'], ['outcomeSeconds', '结果窗（秒）'],
  ['thresholdMinUsd', '起始阈值（USD）'], ['thresholdStepUsd', '阈值步长（USD）'], ['thresholdMaxUsd', '结束阈值（USD）'],
  ['direction', '触发方向'], ['priceLevelMode', '价位分组'], ['quoteAgeMs', '报价有效期（ms）'],
  ['delayMs', '模拟延迟（ms）'], ['commissionUsd', '往返佣金（USD／单位）'], ['slippageUsd', '往返滑点（USD／单位）'],
] satisfies ReadonlyArray<readonly [keyof DialogueCard, string]>;

export function completedDemo(run?: DialogueRun): run is DialogueRun & { result: NonNullable<DialogueRun['result']> } {
  return run?.state === 'COMPLETED' && /^synthetic-[a-z0-9-]+$/.test(run.dataVersion)
    && run.result?.disposition === 'INSUFFICIENT_EVIDENCE' && Array.isArray(run.result.cells);
}

export function downloadDemoReceipt(run?: DialogueRun): void {
  if (!completedDemo(run)) return;
  const receipt = {
    schema: 'ALPHARSIX_SYNTHETIC_RESEARCH_RECEIPT_V1',
    classification: 'SYNTHETIC',
    warning: '合成演示｜证据不足：不用于交易、阈值推荐或策略验证。',
    dataVersion: run.dataVersion,
    createdAtUtcMs: run.createdAtUtcMs,
    cardHash: run.cardHash,
    card: Object.fromEntries(demoRuleFields.map(([key]) => [key, run.card[key]])),
    result: {
      disposition: 'INSUFFICIENT_EVIDENCE',
      events: run.result.events,
      cells: run.result.cells.map(({ band, thresholdUsd, direction, events, hits, netMeanUsd }) =>
        ({ band, thresholdUsd, direction, events, hits, netMeanUsd })),
    },
  };
  downloadTextFile('alpharsix-synthetic-research-receipt.json', JSON.stringify(receipt, null, 2), 'application/json;charset=utf-8');
}
