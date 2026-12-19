import { defineStore } from 'pinia';
import { ref } from 'vue';
import {
  fetchAlphaRsiHealth,
  fetchEaProfiles,
  fetchHarnessConfig
} from '@/api/alphaRsi';
import type { AlphaRsiHealth, EaProfileRecord, HarnessConfig } from '@/types/alphaRsi';

export const useAlphaRsiStore = defineStore('alphaRsi', () => {
  const health = ref<AlphaRsiHealth | null>(null);
  const healthError = ref<string | null>(null);
  const profiles = ref<EaProfileRecord[]>([]);
  const harnessConfig = ref<HarnessConfig | null>(null);

  async function refreshHealth(): Promise<void> {
    try {
      health.value = await fetchAlphaRsiHealth();
      healthError.value = null;
    } catch (err: unknown) {
      // Never show green stale status on failure
      health.value = null;
      healthError.value = err instanceof Error ? err.message : '无法连接 α-Rsi 服务';
    }
  }

  async function refreshConfigData(): Promise<void> {
    const [p, cfg] = await Promise.all([fetchEaProfiles(), fetchHarnessConfig()]);
    profiles.value = p;
    harnessConfig.value = cfg;
  }

  return {
    health,
    healthError,
    profiles,
    harnessConfig,
    refreshHealth,
    refreshConfigData
  };
});
