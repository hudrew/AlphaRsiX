import { defineStore } from 'pinia';
import { computed, ref } from 'vue';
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
  HarnessConfig,
  SeedCampaignDraft
} from '@/types/alphaRsi';

export type AlphaRsiHealthState = 'idle' | 'loading' | 'ready' | 'error';

export const useAlphaRsiStore = defineStore('alphaRsi', () => {
  const health = ref<AlphaRsiHealth | null>(null);
  const healthState = ref<AlphaRsiHealthState>('idle');
  const lastHealthAtUtcMs = ref<number | null>(null);
  const healthError = ref<string | null>(null);
  const profiles = ref<EaProfileRecord[]>([]);
  const harnessConfig = ref<HarnessConfig | null>(null);
  const campaigns = ref<CampaignRecord[]>([]);
  const candidates = ref<CandidatePromotionRecord[]>([]);
  const pendingSeedDraft = ref<SeedCampaignDraft | null>(null);

  function setPendingSeedDraft(draft: SeedCampaignDraft | null): void {
    pendingSeedDraft.value = draft ? { ...draft } : null;
  }

  function clearPendingSeedDraft(): void {
    pendingSeedDraft.value = null;
  }

  // Fail-Closed: only grant ADMIN privileges when health probe succeeded and explicitly returned ADMIN
  const isAdmin = computed(() => healthState.value === 'ready' && health.value?.currentRole === 'ADMIN');

  async function refreshHealth(silent = false): Promise<void> {
    if (!silent || healthState.value === 'idle') {
      healthState.value = 'loading';
    }
    try {
      const res = await fetchAlphaRsiHealth();
      health.value = res;
      healthState.value = 'ready';
      lastHealthAtUtcMs.value = Date.now();
      healthError.value = null;
    } catch (err: unknown) {
      // Never show green stale status or keep ADMIN rights on failure (Fail-Closed)
      health.value = null;
      healthState.value = 'error';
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
    healthState,
    lastHealthAtUtcMs,
    healthError,
    isAdmin,
    profiles,
    harnessConfig,
    campaigns,
    candidates,
    pendingSeedDraft,
    setPendingSeedDraft,
    clearPendingSeedDraft,
    refreshHealth,
    refreshConfigData,
    refreshArenaData,
    refreshCandidates
  };
});
