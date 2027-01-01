import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import AlphaRsiArenaPane from '@/components/alpha-rsi/AlphaRsiArenaPane.vue';
import CreateCampaignDialog from '@/components/alpha-rsi/CreateCampaignDialog.vue';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { CampaignRecord, SeedCampaignDraft } from '@/types/alphaRsi';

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
  enableAutoUnmount(afterEach);

  beforeEach(() => {
    setActivePinia(createPinia());
    MockEventSource.instances = [];
    vi.stubGlobal('EventSource', MockEventSource as unknown as typeof EventSource);
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('opens the seeded dialog after loading data on the first visit to the arena', async () => {
    const store = useAlphaRsiStore();
    let finishLoading!: () => void;
    vi.spyOn(store, 'refreshArenaData').mockReturnValue(new Promise<void>((resolve) => {
      finishLoading = resolve;
    }));
    vi.spyOn(store, 'refreshConfigData').mockResolvedValue(undefined);
    const draft: SeedCampaignDraft = {
      diagnosisId: '',
      campaignName: 'Frozen EA v2',
      profileId: 'ea_1',
      strategyVersionId: 'ver_2',
      symbol: 'XAUUSD',
      evolutionLevel: 'L1_SET',
      timeframe: 'M15',
      targetParamKeys: ['InpFast']
    };
    const wrapper = mount(AlphaRsiArenaPane, {
      props: { seedDraft: draft },
      global: { plugins: [ElementPlus], stubs: { TrialDiffDrawer: true, CreateCampaignDialog: true } }
    });
    const dialog = wrapper.getComponent(CreateCampaignDialog);
    expect(dialog.props('visible')).toBe(false);
    expect(wrapper.emitted('seed-consumed')).toBeUndefined();

    finishLoading();
    await flushPromises();

    expect(dialog.props('visible')).toBe(true);
    expect(dialog.props('seedDraft')).toEqual(draft);
    expect(wrapper.emitted('seed-consumed')).toHaveLength(1);
  });

  it('tracks the selected campaign and reports SSE and polling failures', async () => {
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
    const refreshArena = vi.spyOn(store, 'refreshArenaData').mockResolvedValue(undefined);
    vi.spyOn(store, 'refreshConfigData').mockResolvedValue(undefined);

    const wrapper = mount(AlphaRsiArenaPane, {
      global: {
        plugins: [ElementPlus],
        stubs: {
          TrialDiffDrawer: true,
          CreateCampaignDialog: true
        }
      }
    });
    await flushPromises();

    const stepper = wrapper.get('.stepper-card');
    expect(stepper.text()).toContain('CREATED');
    const [stream] = MockEventSource.instances;
    expect(stream).toBeDefined();
    stream.onopen?.();
    await flushPromises();
    expect(stepper.text()).toContain('SSE 实时流在线');

    store.campaigns = [makeCampaign('RUNNING')];
    await flushPromises();
    expect(stepper.text()).toContain('RUNNING');

    stream.onerror?.();
    await flushPromises();
    expect(stepper.text()).toContain('轮询降级 5s');
    expect(stepper.text()).not.toContain('SSE 实时流在线');

    refreshArena.mockRejectedValueOnce(new Error('poll unavailable'));
    await vi.advanceTimersByTimeAsync(5000);
    expect(stepper.text()).toContain('连接断开 / 拉取失败');
  });
});
