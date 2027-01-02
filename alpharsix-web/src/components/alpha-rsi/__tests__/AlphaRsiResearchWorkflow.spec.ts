import { afterEach, describe, expect, it, vi } from 'vitest';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import ElementPlus from 'element-plus';
import AlphaRsiWorkflowGuide from '@/components/alpha-rsi/AlphaRsiWorkflowGuide.vue';
import AiPatternCopilotCard from '@/components/alpha-rsi/AiPatternCopilotCard.vue';
import CreateCampaignDialog from '@/components/alpha-rsi/CreateCampaignDialog.vue';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { DiagnosisRecord, EaProfileRecord } from '@/types/alphaRsi';

const mocks = vi.hoisted(() => ({
  fetchStrategyVersions: vi.fn(),
  fetchDiagnoses: vi.fn(),
  createCampaign: vi.fn(),
  elMessageSuccess: vi.fn(),
  elMessageWarning: vi.fn(),
  elMessageError: vi.fn()
}));

vi.mock('@/api/alphaRsi', () => ({
  fetchStrategyVersions: mocks.fetchStrategyVersions,
  fetchDiagnoses: mocks.fetchDiagnoses,
  createCampaign: mocks.createCampaign
}));

vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>();
  return {
    ...actual,
    ElMessage: {
      success: mocks.elMessageSuccess,
      warning: mocks.elMessageWarning,
      error: mocks.elMessageError
    }
  };
});

enableAutoUnmount(afterEach);

const SAMPLE_PROFILE: EaProfileRecord = {
  profileId: 'prof-gold-1',
  eaName: 'GoldRsiBreakout',
  symbol: 'XAUUSD',
  magicNumber: 1001,
  baseMq5Path: 'Experts/GoldRsiBreakout.mq5',
  coreManifestSha256: 'abc123',
  coreFiles: ['Core/Risk.mqh'],
  evolvableSlots: ['Slots/EntryFilter.mqh'],
  paramBounds: {
    InpRsiPeriod: { min: 7, max: 21, step: 2, integer: true, description: 'RSI 周期' },
    InpStopLossAtr: { min: 1.0, max: 3.0, step: 0.25, integer: false, description: '止损倍数' },
    InpMaxSpreadPips: { min: 1.5, max: 4.0, step: 0.5, integer: false, description: '最大点差' }
  },
  baseSetContent: 'InpRsiPeriod=14\nInpStopLossAtr=1.5\nInpMaxSpreadPips=2.5\n',
  baseSetSha256: 'set-sha',
  status: 'ACTIVE',
  createdAtUtcMs: 1700000000000,
  updatedAtUtcMs: 1700000000000,
  activeVersionId: 'ver-1',
  supportedTimeframes: ['M5', 'M15', 'H1'],
  defaultTimeframe: 'M5'
};

describe('α-Rsi 5-step research workflow & AI dual-mode copilot', () => {
  it('renders 5 top-to-bottom workflow stages and emits navigation events in AlphaRsiWorkflowGuide', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const store = useAlphaRsiStore();
    store.health = {
      aiHarnessOnline: true,
      aiHarnessStatus: 'UP',
      aiHarnessProvider: 'openai',
      aiHarnessModel: 'gpt-4o-mini',
      aiHarnessError: null,
      mt5WorkerOnline: true,
      storageMode: 'POSTGRES',
      totalSnapshots: 120,
      totalProfiles: 2,
      runningCampaigns: 1,
      pendingApprovals: 0,
      holdoutIsolated: true,
      checkedAtUtcMs: Date.now()
    };

    const wrapper = mount(AlphaRsiWorkflowGuide, {
      props: { activeTab: 'assets' },
      global: { plugins: [pinia, ElementPlus] }
    });

    const stepItems = wrapper.findAll('.step-item');
    expect(stepItems).toHaveLength(5);
    expect(stepItems.map((c) => c.find('.step-label').text())).toEqual([
      '策略资产与选参',
      '数据归因与找规律',
      '自进化实验场',
      '盲测晋升与导出',
      '门禁与模型配置'
    ]);

    await stepItems[1].trigger('click');
    expect(wrapper.emitted('navigate')?.[0]).toEqual(['attribution']);

    await wrapper.find('.guide-actions button').trigger('click');
    expect(wrapper.find('.glossary-grid').exists()).toBe(true);
  });

  it('supports AUTO and GUIDED modes in AiPatternCopilotCard and extracts matched EA params into launch-evolution', async () => {
    const diagnosis: DiagnosisRecord = {
      diagnosisId: 'diag-1',
      profileId: 'prof-gold-1',
      symbol: 'XAUUSD',
      queryFilter: {},
      inputStatsSha256: 'deadbeef1234567890',
      sampleCount: 180,
      provider: 'openai',
      model: 'gpt-4o-mini',
      promptVersion: 'v2',
      findings: {
        top_edge_zones: ['伦敦盘口中低点差区间期望 +0.42R'],
        top_bleed_zones: ['亚盘尾盘点差偏高导致连续止损']
      },
      hypotheses: [
        {
          title: '收紧最大点差与止损倍数',
          target_slot: 'L1_SET',
          rationale: '高点差时段 InpMaxSpreadPips 与 InpStopLossAtr 过宽放大回撤',
          evidence_summary: '点差/ATR > 0.35 时胜率下降 18%',
          proposed_change: '将 InpMaxSpreadPips 收紧至 2.0-3.0，并优化 InpStopLossAtr',
          falsification_criteria: 'OOS 期望提升 >= +0.10R 且样本 >= 80'
        }
      ],
      tokenUsage: 950,
      latencyMs: 620,
      createdBy: 'admin',
      createdAtUtcMs: Date.now()
    };

    const wrapper = mount(AiPatternCopilotCard, {
      props: {
        symbol: 'XAUUSD',
        timeframe: 'M15',
        sampleCount: 180,
        boundProfile: SAMPLE_PROFILE,
        latestDiagnosis: diagnosis,
        loading: false,
        isAdmin: true
      },
      global: { plugins: [ElementPlus] }
    });

    const radios = wrapper.findAll('.el-radio-button__original-radio');
    expect(radios.length).toBeGreaterThanOrEqual(2);
    await radios[1].setValue(true);
    await flushPromises();

    const chipBtn = wrapper.findAll('.quick-prompts button')[0];
    await chipBtn.trigger('click');
    await flushPromises();

    const runBtn = wrapper.find('.action-bar .el-button--primary');
    await runBtn.trigger('click');
    const runEmitted = wrapper.emitted('run')?.[0]?.[0] as Record<string, unknown>;
    expect(runEmitted.researchMode).toBe('GUIDED');
    expect(String(runEmitted.userPrompt)).toContain('点差');
    expect(runEmitted.eaParamNames).toEqual(['InpRsiPeriod', 'InpStopLossAtr', 'InpMaxSpreadPips']);

    const launchBtn = wrapper.find('.hyp-footer button');
    await launchBtn.trigger('click');
    const draft = wrapper.emitted('launch-evolution')?.[0]?.[0] as Record<string, unknown>;
    expect(draft.profileId).toBe('prof-gold-1');
    expect(draft.timeframe).toBe('M15');
    expect(draft.targetParamKeys).toEqual(['InpStopLossAtr', 'InpMaxSpreadPips']);
  });

  it('batch-creates parallel campaigns across selected timeframes with selected EA param subset', async () => {
    const pinia = createPinia();
    setActivePinia(pinia);
    const store = useAlphaRsiStore();
    store.profiles = [SAMPLE_PROFILE];
    mocks.fetchDiagnoses.mockResolvedValue([]);
    mocks.fetchStrategyVersions.mockResolvedValue([
      {
        versionId: 'ver-1',
        profileId: 'prof-gold-1',
        versionNo: 1,
        parentVersionId: null,
        originTrialId: null,
        eaName: 'GoldRsiBreakout',
        symbol: 'XAUUSD',
        magicNumber: 1001,
        baseMq5Path: 'Experts/GoldRsiBreakout.mq5',
        coreManifestSha256: 'abc123',
        coreFiles: [],
        evolvableSlots: [],
        paramBounds: SAMPLE_PROFILE.paramBounds,
        baseSetContent: SAMPLE_PROFILE.baseSetContent,
        baseSetSha256: 'set-sha',
        searchSpaceSha256: 'sp-sha',
        manifest: {},
        manifestSha256: 'mf-sha',
        contentFingerprint: 'fp-1',
        changeReason: 'initial',
        legacyUnverified: false,
        createdAtUtcMs: 1700000000000,
        supportedTimeframes: ['M5', 'M15', 'H1'],
        defaultTimeframe: 'M5'
      }
    ]);
    mocks.createCampaign.mockImplementation(async (req) => ({
      campaignId: `camp-${req.timeframe}`,
      campaignName: req.campaignName,
      profileId: req.profileId,
      symbol: req.symbol,
      timeframe: req.timeframe,
      targetParamKeys: req.targetParamKeys
    }));

    const wrapper = mount(CreateCampaignDialog, {
      props: {
        visible: false,
        seedDraft: {
          diagnosisId: 'diag-1',
          campaignName: '点差与止损聚焦研究',
          evolutionLevel: 'L1_SET',
          symbol: 'XAUUSD',
          profileId: 'prof-gold-1',
          timeframe: 'M5',
          targetParamKeys: ['InpStopLossAtr', 'InpMaxSpreadPips'],
          researchPrompt: '聚焦美盘高点差过滤'
        }
      },
      global: { plugins: [pinia, ElementPlus] }
    });

    await wrapper.setProps({ visible: true });
    await flushPromises();

    const vm = wrapper.vm as unknown as {
      form: {
        selectedTimeframes: string[];
        profileId: string;
        strategyVersionId: string;
        researchPrompt: string;
      };
      campaignParamRows: Array<{ key: string; enabled: boolean }>;
      submitCreate: () => Promise<void>;
    };

    expect(vm.form.profileId).toBe('prof-gold-1');
    expect(vm.campaignParamRows.filter((r) => r.enabled).map((r) => r.key)).toEqual([
      'InpStopLossAtr',
      'InpMaxSpreadPips'
    ]);

    vm.form.selectedTimeframes = ['M5', 'M15'];
    await vm.submitCreate();
    await flushPromises();

    expect(mocks.createCampaign).toHaveBeenCalledTimes(2);
    expect(mocks.createCampaign.mock.calls[0][0]).toMatchObject({
      profileId: 'prof-gold-1',
      strategyVersionId: 'ver-1',
      timeframe: 'M5',
      targetParamKeys: ['InpStopLossAtr', 'InpMaxSpreadPips'],
      researchPrompt: '聚焦美盘高点差过滤',
      budgetConfig: {
        requireBaselineAnchor: true,
        minExploreGenerations: 6
      }
    });
    expect(mocks.createCampaign.mock.calls[1][0]).toMatchObject({
      timeframe: 'M15',
      targetParamKeys: ['InpStopLossAtr', 'InpMaxSpreadPips']
    });
  }, 15_000);
});
