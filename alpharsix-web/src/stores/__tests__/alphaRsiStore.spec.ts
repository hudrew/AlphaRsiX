import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import * as api from '@/api/alphaRsi';
import type { AlphaRsiHealth } from '@/types/alphaRsi';

vi.mock('@/api/alphaRsi', async () => {
  const actual = await vi.importActual<typeof import('@/api/alphaRsi')>('@/api/alphaRsi');
  return {
    ...actual,
    fetchAlphaRsiHealth: vi.fn()
  };
});

function mockHealth(role: string): AlphaRsiHealth {
  return {
    aiHarnessOnline: true,
    aiHarnessStatus: 'UP',
    aiHarnessProvider: 'deepseek',
    aiHarnessModel: 'deepseek-chat',
    aiHarnessError: null,
    mt5WorkerOnline: true,
    storageMode: 'POSTGRES',
    totalSnapshots: 120,
    totalProfiles: 1,
    runningCampaigns: 0,
    pendingApprovals: 1,
    holdoutIsolated: true,
    checkedAtUtcMs: Date.now(),
    currentRole: role
  };
}

describe('alphaRsiStore Fail-Closed RBAC & healthState', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
  });

  it('starts Fail-Closed (isAdmin=false) in idle and error states', async () => {
    const store = useAlphaRsiStore();
    expect(store.healthState).toBe('idle');
    expect(store.isAdmin).toBe(false);

    vi.mocked(api.fetchAlphaRsiHealth).mockRejectedValueOnce(new Error('network down'));
    await store.refreshHealth(true);
    expect(store.healthState).toBe('error');
    expect(store.isAdmin).toBe(false);
  });

  it('grants isAdmin only when healthState is ready and currentRole is ADMIN', async () => {
    const store = useAlphaRsiStore();

    vi.mocked(api.fetchAlphaRsiHealth).mockResolvedValueOnce(mockHealth('VIEWER'));
    await store.refreshHealth(true);
    expect(store.healthState).toBe('ready');
    expect(store.isAdmin).toBe(false);

    vi.mocked(api.fetchAlphaRsiHealth).mockResolvedValueOnce(mockHealth('ADMIN'));
    await store.refreshHealth(true);
    expect(store.healthState).toBe('ready');
    expect(store.isAdmin).toBe(true);
  });
});
