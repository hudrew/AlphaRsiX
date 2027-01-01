import { describe, expect, it } from 'vitest';
import { mount } from '@vue/test-utils';
import Mt5TesterSettingsTab from '@/components/mt5-backtest/Mt5TesterSettingsTab.vue';
import Mt5TesterInputsTab from '@/components/mt5-backtest/Mt5TesterInputsTab.vue';
import Mt5TesterDealsTab from '@/components/mt5-backtest/Mt5TesterDealsTab.vue';
import AlphaRsiAttributionFilterBar from '@/components/alpha-rsi/AlphaRsiAttributionFilterBar.vue';
import type { Mt5RunnerJobForm, Mt5RunnerParameter } from '@/composables/useMt5BacktestRunner';

describe('Extracted MT5 Strategy Tester & α-Rsi Attribution components', () => {
  it('renders Mt5TesterSettingsTab and emits date preset and submit events', async () => {
    const jobForm: Mt5RunnerJobForm = {
      name: 'XAUUSD H1 Baseline',
      eaPath: 'MyTrendBreakoutEA.ex5',
      strategyId: '',
      symbols: ['XAUUSD', 'EURUSD'],
      timeframes: ['M15', 'H1'],
      fromDate: '2026-01-01',
      toDate: '2026-06-01',
      model: 4,
      executionMode: 0,
      spread: 15,
      deposit: 10000,
      currency: 'USD',
      leverage: '1:100',
      forwardMode: 0,
      forwardDate: '',
      optimization: 0,
      optimizationCriterion: 6,
      visual: false,
      mockRun: false,
      liveCurve: false,
      archiveMode: 'AUTO',
      parentArchiveId: 'arch-001',
      notes: 'test',
      parameters: []
    };

    const wrapper = mount(Mt5TesterSettingsTab, {
      props: {
        jobForm,
        discoveredExperts: ['MyTrendBreakoutEA.ex5'],
        symbolChoices: ['XAUUSD', 'EURUSD'],
        mt5LiveStrategies: [],
        canStreamCurve: true,
        submittingJob: false
      }
    });

    expect(wrapper.text()).toContain('开始 (4)');
    expect(wrapper.text()).toContain('复跑父档: arch-001');

    const presetBtn = wrapper.findAll('button').find((b) => b.text().trim() === '3M');
    expect(presetBtn).toBeDefined();
    await presetBtn!.trigger('click');
    expect(wrapper.emitted('apply-date-preset')).toEqual([[3]]);

    const startBtn = wrapper.find('.mt5-start-btn');
    await startBtn.trigger('click');
    expect(wrapper.emitted('submit-job')).toHaveLength(1);
  });

  it('renders Mt5TesterInputsTab and emits add-row, download-set, and remove-row', async () => {
    const parameters: Mt5RunnerParameter[] = [
      { name: 'InpLots', value: '0.10', start: '0.05', step: '0.05', stop: '0.30', optimize: false },
      { name: 'InpStopLoss', value: '300', start: '200', step: '50', stop: '500', optimize: true }
    ];

    const wrapper = mount(Mt5TesterInputsTab, {
      props: { parameters }
    });

    expect(wrapper.text()).toContain('共 2 项');
    const addBtn = wrapper.findAll('button').find((b) => b.text().includes('新增参数'));
    const exportBtn = wrapper.findAll('button').find((b) => b.text().includes('导出 .set'));
    expect(addBtn).toBeDefined();
    expect(exportBtn).toBeDefined();

    await addBtn!.trigger('click');
    await exportBtn!.trigger('click');
    expect(wrapper.emitted('add-row')).toHaveLength(1);
    expect(wrapper.emitted('download-set')).toHaveLength(1);
  });

  it('renders Mt5TesterDealsTab header summary and deal rows', async () => {
    const wrapper = mount(Mt5TesterDealsTab, {
      props: {
        archiveName: 'GoldBreakout v2',
        tradesPage: {
          total: 2,
          page: 1,
          pageSize: 30,
          items: [
            { openTime: '2026-05-01 09:00', closeTime: '2026-05-01 10:00', side: 'BUY', volume: 0.2, openPrice: 3100, closePrice: 3115, netProfit: 300, comment: 'TP' }
          ]
        },
        tradesFilter: { side: 'ALL', outcome: 'ALL' },
        fmtUsd: (v) => `+$${Number(v || 0).toFixed(2)}`
      }
    });

    await wrapper.vm.$nextTick();
    await new Promise((r) => setTimeout(r, 20));
    expect(wrapper.text()).toContain('GoldBreakout v2 · 共 2 笔成交');
    expect(wrapper.text()).toContain('+$300.00');
  });

  it('renders AlphaRsiAttributionFilterBar, toggles advanced filters, and applies heatmap presets', async () => {
    const wrapper = mount(AlphaRsiAttributionFilterBar, {
      props: {
        filters: {
          profileId: '',
          symbol: 'XAUUSD',
          timeframe: 'M5',
          runMode: 'ALL',
          signalAction: 'EXECUTED',
          magicNumber: undefined,
          timeRange: null,
          tzMode: 'UTC'
        },
        heatmapParams: { xFactor: 'session_bucket', yFactor: 'atr_pct_rank_60m', bins: 5, metric: 'expectancy_r' },
        compareParams: { liveSourceRefId: '', backtestSourceRefId: '', toleranceSec: 5 },
        profiles: [],
        timeframeOptions: ['M5', 'M15', 'H1'],
        factorOptions: [
          { label: '交易盘口时段', value: 'session_bucket' },
          { label: '60m ATR 分位', value: 'atr_pct_rank_60m' }
        ],
        heatmapPresets: [
          { label: '时段 × 持仓时长', x: 'session_bucket', y: 'hold_duration_sec' }
        ],
        refreshing: false,
        loadingSample: false,
        isAdmin: true
      }
    });

    expect(wrapper.find('.advanced-filter-row').exists()).toBe(false);
    const advBtn = wrapper.findAll('button').find((b) => b.text().includes('高级筛选'));
    expect(advBtn).toBeDefined();
    await advBtn!.trigger('click');
    expect(wrapper.find('.advanced-filter-row').exists()).toBe(true);

    const presetBtn = wrapper.findAll('button').find((b) => b.text().includes('时段 × 持仓时长'));
    expect(presetBtn).toBeDefined();
    await presetBtn!.trigger('click');
    expect(wrapper.emitted('apply-preset')).toEqual([['session_bucket', 'hold_duration_sec']]);
  });
});
