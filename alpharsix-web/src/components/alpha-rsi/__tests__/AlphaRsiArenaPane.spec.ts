import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { flushPromises, mount } from '@vue/test-utils';
import AlphaRsiArenaPane from '@/components/alpha-rsi/AlphaRsiArenaPane.vue';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import * as api from '@/api/alphaRsi';
import type { CampaignRecord } from '@/types/alphaRsi';

vi.mock('@/api/alphaRsi', async () => {
  const actual = await vi.importActual<typeof import('@/api/alphaRsi')>('@/api/alphaRsi');
  return {
    ...actual,
    fetchCampaignTrials: vi.fn().mockResolvedValue([]),
    fetchCampaignMemories: vi.fn().mockResolvedValue([]),
    startCampaign: vi.fn().mockResolvedValue({
      campaignId: 'camp_1',
      status: 'RUNNING',
      message: 'started',
      updatedAtUtcMs: Date.now()
    }),
    stopCampaign: vi.fn().mockResolvedValue({
      campaignId: 'camp_1',
      status: 'STOPPED',
      message: 'stopped',
      updatedAtUtcMs: Date.now()
    })
  };
});

class MockEventSource {
  static instances: MockEventSource[] = [];
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;
  listeners: Record<string, ((e: MessageEvent) => void)[]> = {};
  constructor(public url: string) {
    MockEventSource.instances.push(this);
  }
  addEventListener(type: string, cb: (e: MessageEvent) => void) {
    (this.listeners[type] ||= []).push(cb);
  }
  close() {}
}

function makeCampaign(status: string): CampaignRecord {
  return {
    campaignId: 'camp_1',
    campaignName: 'XAUUSD Sprint',
    profileId: 'ea_1',
    seedDiagnosisId: null,
    symbol: 'XAUUSD',
    evolutionLevel: 'L1_SET',
    datasetRole: 'TRAIN_VALID',
    trainStartUtcMs: Date.UTC(2025, 0, 1),
    trainEndUtcMs: Date.UTC(2025, 6, 1),
    validStartUtcMs: Date.UTC(2025, 6, 2),
    validEndUtcMs: Date.UTC(2025, 9, 1),
    embargoSec: 3600,
    wfaFolds: 4,
    harnessPolicy: {},
    budgetConfig: {},
    maxGenerations: 10,
    currentGeneration: 0,
    totalTrialsN: 0,
    tokenUsageTotal: 0,
    bestTrialId: null,
    bestFitnessScore: null,
    status,
    stopReason: null,
    createdBy: 'admin',
    createdAtUtcMs: Date.now(),
    updatedAtUtcMs: Date.now()
  };
}

describe('AlphaRsiArenaPane SSE reactivity & error fallback', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    MockEventSource.instances = [];
    vi.stubGlobal('EventSource', MockEventSource as unknown as typeof EventSource);
    vi.clearAllMocks();
  });

  it('tracks selectedCampaign reactively and shows red SSE fallback state on stream error', async () => {
    const store = useAlphaRsiStore();
    store.healthState = 'ready';
    store.health = {
      aiHarnessOnline: true,
      aiHarnessStatus: 'UP',
      aiHarnessProvider: 'deepseek',
      aiHarnessModel: 'deepseek-chat',
      aiHarnessError: null,
      mt5WorkerOnline: true,
      storageMode: 'MEMORY',
      totalSnapshots: 0,
      totalProfiles: 1,
      runningCampaigns: 0,
      pendingApprovals: 0,
      holdoutIsolated: true,
      checkedAtUtcMs: Date.now(),
      currentRole: 'ADMIN'
    };
    store.campaigns = [makeCampaign('CREATED')];
    vi.spyOn(store, 'refreshArenaData').mockResolvedValue(undefined);

    const wrapper = mount(AlphaRsiArenaPane, {
      global: {
        stubs: {
          HarnessPipelineStepper: true,
          TrialDiffDrawer: true,
          CreateCampaignDialog: true
        }
      }
    });
    await flushPromises();

    expect(MockEventSource.instances.length).toBeGreaterThan(0);
    // Simulate SSE disconnect -> switches to error/polling fallback instead of keeping green state
    MockEventSource.instances[0].onerror?.();
    await flushPromises();
    expect(wrapper.text()).toContain('SSE 断连');

    // Store mutation from CREATED -> RUNNING updates UI reactively
    store.campaigns = [makeCampaign('RUNNING')];
    await flushPromises();
    expect(wrapper.text()).toContain('RUNNING');
  });
});
