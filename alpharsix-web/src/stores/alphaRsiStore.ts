import { defineStore } from 'pinia';
import { ref } from 'vue';
import {
  fetchAlphaRsiHealth,
  fetchCampaigns,
  fetchCandidates,
  fetchEaProfiles,
  fetchHarnessConfig
} from '@/api/alphaRsi';
import type {
  AlphaRsiHealth,
  CampaignRecord,
  CandidatePromotionRecord,
  EaProfileRecord,
  HarnessConfig
} from '@/types/alphaRsi';

export const useAlphaRsiStore = defineStore('alphaRsi', () => {
  const health = ref<AlphaRsiHealth | null>(null);
  const healthError = ref<string | null>(null);
  const profiles = ref<EaProfileRecord[]>([]);
  const harnessConfig = ref<HarnessConfig | null>(null);
  const campaigns = ref<CampaignRecord[]>([]);
  const candidates = ref<CandidatePromotionRecord[]>([]);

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

  async function refreshArenaData(): Promise<void> {
    const [c, p] = await Promise.all([fetchCampaigns(), fetchEaProfiles()]);
    campaigns.value = c;
    profiles.value = p;
  }

  async function refreshCandidates(): Promise<void> {
    candidates.value = await fetchCandidates();
  }

  return {
    health,
    healthError,
    profiles,
    harnessConfig,
    campaigns,
    candidates,
    refreshHealth,
    refreshConfigData,
    refreshArenaData,
    refreshCandidates
  };
});
