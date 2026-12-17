import { defineStore } from 'pinia';
import { shallowRef } from 'vue';

export type CopilotPage = 'chart' | 'matrix' | 'research' | 'mt5-backtest';
export interface CopilotContext { page: CopilotPage; symbol: string; timeframe: string; jobId?: string; trialId?: string }
type ResearchTask = { id: string; queue_code?: string; state?: string; summary?: { classification: string } };
const validJobId = (id: unknown): id is string => typeof id === 'string' && /^[A-Za-z0-9][A-Za-z0-9_-]{0,95}$/.test(id);
const validTrialId = (id: unknown): id is string => typeof id === 'string' && /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(id);

export function approvedTrainId(task?: ResearchTask): string | undefined {
  if (task?.queue_code === 'DEV' && task.state === 'COMPLETED' && task.summary?.classification === 'TRAIN'
    && validTrialId(task.id)) return task.id;
}

export const useCopilotContextStore = defineStore('copilot-context', () => {
  const context = shallowRef<CopilotContext>();
  let owner: symbol | undefined;

  function publish(source: symbol, next: CopilotContext) {
    owner = source;
    context.value = {
      page: next.page, symbol: next.symbol, timeframe: next.timeframe,
      jobId: next.page === 'mt5-backtest' && validJobId(next.jobId) ? next.jobId : undefined,
      trialId: next.page === 'research' && validTrialId(next.trialId) ? next.trialId : undefined,
    };
  }
  function clear(source: symbol) {
    if (owner !== source) return;
    context.value = undefined;
    owner = undefined;
  }
  return {context, publish, clear};
});
