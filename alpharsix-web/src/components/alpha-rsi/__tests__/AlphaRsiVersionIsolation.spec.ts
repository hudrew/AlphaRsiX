import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import ElementPlus from 'element-plus';
import CreateCampaignDialog from '@/components/alpha-rsi/CreateCampaignDialog.vue';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import * as api from '@/api/alphaRsi';

vi.mock('@/api/alphaRsi', async () => {
  const actual = await vi.importActual<typeof import('@/api/alphaRsi')>('@/api/alphaRsi');
  return {
    ...actual,
    fetchDiagnoses: vi.fn().mockResolvedValue([]),
    fetchStrategyVersions: vi.fn().mockResolvedValue([
      {
        versionId: 'ver_v2_frozen',
        profileId: 'ea_p1',
        versionNo: 2,
        parentVersionId: 'ver_v1_frozen',
        originTrialId: null,
        eaName: 'GoldEA',
        symbol: 'XAUUSD',
        magicNumber: 1001,
        baseMq5Path: 'Core/GoldEA_v2.mq5',
        coreManifestSha256: '2'.repeat(64),
        coreFiles: ['Core/FeatureExtractor.mqh'],
        evolvableSlots: ['Slots/AlphaParams.mqh'],
        paramBounds: { InpRsiLen: { min: 8, max: 24, step: 2, integer: true } },
        baseSetContent: 'InpRsiLen=14\n',
        baseSetSha256: '3'.repeat(64),
        searchSpaceSha256: '4'.repeat(64),
        manifest: {},
        manifestSha256: '5'.repeat(64),
        contentFingerprint: '6'.repeat(64),
        changeReason: 'Updated entry logic',
        legacyUnverified: false,
        createdAtUtcMs: 1_750_000_000_000
      }
    ]),
    createCampaign: vi.fn().mockImplementation(async (req) => ({
      campaignId: 'camp_new_1',
      campaignName: req.campaignName,
      profileId: req.profileId,
      strategyVersionId: req.strategyVersionId,
      seedDiagnosisId: null,
      symbol: req.symbol || 'XAUUSD',
      evolutionLevel: req.evolutionLevel || 'L1_SET',
      datasetRole: 'TRAIN_VALID',
      trainStartUtcMs: req.trainStartUtcMs,
      trainEndUtcMs: req.trainEndUtcMs,
      validStartUtcMs: req.validStartUtcMs,
      validEndUtcMs: req.validEndUtcMs,
      embargoSec: req.embargoSec || 3600,
      wfaFolds: req.wfaFolds || 4,
      harnessPolicy: {},
      budgetConfig: {},
      maxGenerations: 20,
      currentGeneration: 0,
      totalTrialsN: 0,
      tokenUsageTotal: 0,
      bestTrialId: null,
      bestFitnessScore: null,
      status: 'CREATED',
      stopReason: null,
      createdBy: 'admin',
      createdAtUtcMs: 1_750_000_000_000,
      updatedAtUtcMs: 1_750_000_000_000
    }))
  };
});

describe('CreateCampaignDialog immutable strategy version binding', () => {
  enableAutoUnmount(afterEach);

  beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
  });

  it('loads immutable strategy versions for the selected profile and binds activeVersionId', async () => {
    const store = useAlphaRsiStore();
    store.profiles = [
      {
        profileId: 'ea_p1',
        eaName: 'GoldEA',
        symbol: 'XAUUSD',
        magicNumber: 1001,
        baseMq5Path: 'Core/GoldEA_v2.mq5',
        coreManifestSha256: '2'.repeat(64),
        coreFiles: ['Core/FeatureExtractor.mqh'],
        evolvableSlots: ['Slots/AlphaParams.mqh'],
        paramBounds: { InpRsiLen: { min: 8, max: 24, step: 2, integer: true } },
        baseSetContent: 'InpRsiLen=14\n',
        baseSetSha256: '3'.repeat(64),
        status: 'ACTIVE',
        createdAtUtcMs: 1_750_000_000_000,
        updatedAtUtcMs: 1_750_000_000_000,
        activeVersionId: 'ver_v2_frozen'
      }
    ];

    const wrapper = mount(CreateCampaignDialog, {
      props: { visible: false },
      global: { plugins: [ElementPlus] }
    });
    await wrapper.setProps({ visible: true });
    await flushPromises();

    expect(api.fetchStrategyVersions).toHaveBeenCalledExactlyOnceWith('ea_p1');
    const vm = wrapper.vm as unknown as {
      form: { campaignName: string; strategyVersionId: string };
      submitCreate: () => Promise<void>;
    };
    expect(vm.form.strategyVersionId).toBe('ver_v2_frozen');

    vm.form.campaignName = 'V2 Frozen Campaign';
    await vm.submitCreate();
    await flushPromises();

    expect(api.createCampaign).toHaveBeenCalledWith(
      expect.objectContaining({
        profileId: 'ea_p1',
        strategyVersionId: 'ver_v2_frozen'
      })
    );

    await wrapper.setProps({ visible: false });
    await wrapper.setProps({ visible: true });
    await flushPromises();
    expect(api.fetchStrategyVersions).toHaveBeenCalledTimes(2);
    expect(vm.form.strategyVersionId).toBe('ver_v2_frozen');
  });
});
