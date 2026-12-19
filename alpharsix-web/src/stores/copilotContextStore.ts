import { defineStore } from 'pinia';
import { shallowRef } from 'vue';

export type CopilotPage = 'chart' | 'matrix' | 'mt5-backtest';
export interface CopilotContext { page: CopilotPage; symbol: string; timeframe: string; jobId?: string }
const validJobId = (id: unknown): id is string => typeof id === 'string' && /^[A-Za-z0-9][A-Za-z0-9_-]{0,95}$/.test(id);

export const useCopilotContextStore = defineStore('copilot-context', () => {
  const context = shallowRef<CopilotContext>();
  let owner: symbol | undefined;

  function publish(source: symbol, next: CopilotContext) {
    owner = source;
    context.value = {
      page: next.page, symbol: next.symbol, timeframe: next.timeframe,
      jobId: next.page === 'mt5-backtest' && validJobId(next.jobId) ? next.jobId : undefined,
    };
  }
  function clear(source: symbol) {
    if (owner !== source) return;
    context.value = undefined;
    owner = undefined;
  }
  return {context, publish, clear};
});
