import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import ChartNotesDrawer from '@/components/chart/ChartNotesDrawer.vue';
import ChartOhlcHud from '@/components/chart/ChartOhlcHud.vue';
import ChartStudyToolsPanel from '@/components/chart/ChartStudyToolsPanel.vue';
import {
  formatVolumeToolReason,
  toChartErrorMessage,
  type ChartBarItem
} from '@/components/chart/chartTypes';
import { evaluateNativeQuoteDiagnostics } from '@/components/chart/nativeQuoteDiagnostics';
import { getChartPalette } from '@/styles/chartTheme';

const sampleBar: ChartBarItem = {
  t: 1_700_000_000_000,
  ct: 1_700_000_300_000,
  o: 2350.0,
  h: 2355.5,
  l: 2348.2,
  c: 2354.25,
  vol: 120.5,
  volRatio: 1.85,
  alpharsix: 'HIGH_VOL_TREND',
  dir: 'BULLISH',
  conf: 0.84,
  ema9: 2351.2,
  ema21: 2349.8,
  ema55: 2345.0,
  ema200: 2330.0,
  rsi: 68.4,
  atr14: 4.35,
  atrRatio: 1.42,
  er: 0.76,
  adx: 34,
  chop: 41,
  extra: 0.12
};

describe('chartTypes pure helpers', () => {
  it('maps volume provenance and anchor failure reasons clearly', () => {
    expect(formatVolumeToolReason(null, '回退提示')).toBe('回退提示');
    expect(formatVolumeToolReason('UNKNOWN_VOLUME_PROVENANCE', 'x')).toContain('核验量');
    expect(formatVolumeToolReason('ANCHOR_NOT_COVERED', 'x')).toBe('数据未覆盖锚点');
    expect(formatVolumeToolReason('INSUFFICIENT_BASELINE', 'x')).toBe('预热样本不足');
    expect(formatVolumeToolReason('INVALID_ANCHOR', 'x')).toBe('请先选一根有效 K 线');
    expect(formatVolumeToolReason('ZERO_VOLUME', 'x')).toBe('当前区间数据不足或无法核验');
    expect(toChartErrorMessage(new Error('network fail'))).toBe('network fail');
    expect(toChartErrorMessage(null, '默认错误')).toBe('默认错误');
  });
});

describe('ChartNotesDrawer', () => {
  it('shows anchored bar info and emits submit and delete events', async () => {
    const wrapper = mount(ChartNotesDrawer, {
      props: {
        modelValue: true,
        symbol: 'XAUUSD',
        timeframe: 'M15',
        pinnedBar: sampleBar,
        latestBar: sampleBar,
        chartNotes: [
          {
            id: 'note-1',
            barUtcMs: sampleBar.t,
            price: 2354.25,
            tag: '突破确认',
            content: '放量突破亚洲盘高点'
          }
        ],
        newNoteTag: '突破确认',
        newNoteContent: '观察回踩',
        savingNote: false,
        priceDecimals: 2
      },
      global: {
        stubs: {
          ElDrawer: { props: ['modelValue', 'title'], template: '<section v-if="modelValue"><h4>{{ title }}</h4><slot /></section>' },
          ElSelect: true,
          ElOption: true,
          ElInput: true,
          ElTag: { template: '<span><slot /></span>' },
          ElEmpty: true,
          ElButton: { template: '<button type="button"><slot /></button>' }
        }
      }
    });

    expect(wrapper.text()).toContain('XAUUSD');
    expect(wrapper.text()).toContain('2354.25');
    expect(wrapper.text()).toContain('放量突破亚洲盘高点');

    await wrapper.findAll('button').find((b) => b.text() === '保存')!.trigger('click');
    await wrapper.findAll('button').find((b) => b.text() === '删除')!.trigger('click');

    expect(wrapper.emitted('submit')).toHaveLength(1);
    expect(wrapper.emitted('delete')?.[0]).toEqual(['note-1']);
  });
});

describe('ChartOhlcHud', () => {
  it('renders OHLC values, active EMA overlay, and ATR sub-chart label', () => {
    const wrapper = mount(ChartOhlcHud, {
      props: {
        displayBar: sampleBar,
        visibleOverlays: {
          ema: true,
          boll: false,
          vwap: false,
          vpvr: false,
          keyLevels: false,
          ribbon: true,
          events: false,
          calendar: false
        },
        subMode: 'ATR',
        palette: getChartPalette(true),
        priceDecimals: 2,
        vpData: null,
        keyLevelsData: null,
        isGoldChart: true,
        selectedTimeframe: 'M15'
      }
    });

    expect(wrapper.text()).toContain('2354.25');
    expect(wrapper.text()).toContain('EMA9: 2351.20');
    expect(wrapper.text()).toContain('Wilder ATR(14)');
    expect(wrapper.text()).toContain('USD／盎司');
  });

  it('hides sub-chart floating HUD strip when subMode is NONE', () => {
    const wrapper = mount(ChartOhlcHud, {
      props: {
        displayBar: sampleBar,
        visibleOverlays: {
          ema: false,
          boll: false,
          vwap: false,
          vpvr: false,
          keyLevels: false,
          bombs: false,
          bands: false,
          signals: false,
          calendar: false,
          ribbon: false
        },
        subMode: 'NONE',
        palette: getChartPalette(true),
        priceDecimals: 2,
        vpData: null,
        keyLevelsData: null,
        isGoldChart: true,
        selectedTimeframe: 'M15'
      }
    });

    expect(wrapper.find('.sub-hud-bar').exists()).toBe(false);
    expect(wrapper.text()).toContain('纯裸 K (0 指标)');
  });
});

describe('ChartStudyToolsPanel', () => {
  it('toggles study options, respects cleanChart disable state, and hides unavailable gold native quote placeholder', async () => {
    const wrapper = mount(ChartStudyToolsPanel, {
      props: {
        open: true,
        cleanChart: false,
        chartBatchCurrent: true,
        drawingDisabled: false,
        symbol: 'XAUUSD',
        timeframe: 'M15',
        isGoldChart: true,
        priceDecimals: 2,
        latestBar: sampleBar,
        pinnedBar: sampleBar,
        levelGroups: { day: false, week: false, session: false },
        shownStudyLevels: [],
        showConfluence: false,
        confluenceDetails: [],
        patternGroups: { candles: false, structure: false, breakout: false, divergence: false },
        trendLineStudy: false,
        keltnerStudy: false,
        weightBasis: 'REAL_VOLUME',
        profileScope: 'visible',
        vwapAnchorKind: 'WEEKLY',
        showActivity: true,
        selectedProfile: {
          status: 'UNAVAILABLE',
          reason: 'UNKNOWN_VOLUME_PROVENANCE',
          basis: 'REAL_VOLUME',
          bins: [],
          poc: null,
          val: null,
          vah: null,
          totalVolume: null,
          usedBars: 0,
          valueAreaFraction: 0.7
        },
        selectedVwap: {
          status: 'UNAVAILABLE',
          reason: 'ANCHOR_NOT_COVERED',
          basis: 'REAL_VOLUME',
          anchorUtcMs: null,
          points: [],
          usedBars: 0,
          skippedPartialAnchor: false
        },
        selectedActivity: {
          status: 'READY',
          reason: null,
          basis: 'REAL_VOLUME',
          ratio: 1.65,
          referenceVolume: 100,
          currentVolume: 165,
          t: sampleBar.t,
          lookback: 20
        },
        nativeState: evaluateNativeQuoteDiagnostics(null, null, Date.now())
      },
      global: {
        stubs: {
          ChartDrawingToolbar: true
        }
      }
    });

    expect(wrapper.text()).toContain('暂无所选口径的核验量');
    expect(wrapper.text()).toContain('数据未覆盖锚点');
    expect(wrapper.text()).toContain('1.65× 前 20 根中位数');
    expect(wrapper.text()).not.toContain('原生双边报价：未接入可验证的实时来源');

    await wrapper.findAll('button').find((b) => b.text() === '前日高低收')!.trigger('click');
    await wrapper.findAll('button').find((b) => b.text() === 'Supertrend')!.trigger('click');
    await wrapper.findAll('button').find((b) => b.text() === '应用黄金短线（不保存）')!.trigger('click');

    expect(wrapper.emitted('toggle-level')?.[0]).toEqual(['day']);
    expect(wrapper.emitted('update:trendLineStudy')?.[0]).toEqual([true]);
    expect(wrapper.emitted('apply-short-study')).toHaveLength(1);
  });
});
