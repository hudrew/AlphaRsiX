import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import {
  bjtInputToUtcMs,
  categoryLabel,
  formatCountdownMini,
  formatSymbolPrice,
  goldModeShort,
  toBjtInputString
} from '@/components/calendar/calendarHelpers';
import CalendarOutlookTab from '@/components/calendar/CalendarOutlookTab.vue';
import CalendarEventsTableTab from '@/components/calendar/CalendarEventsTableTab.vue';
import AlertRulesConfigTab from '@/components/alerts/AlertRulesConfigTab.vue';
import AlertHistoryLogTab from '@/components/alerts/AlertHistoryLogTab.vue';
import AlertQualityTab from '@/components/alerts/AlertQualityTab.vue';
import { customCondLabel, type AlertFormState } from '@/components/alerts/types';

const stubs = {
  ElTable: { props: ['data'], template: '<div class="stub-table" :data-count="data?.length ?? 0"><slot /></div>' },
  ElTableColumn: true,
  ElTag: { template: '<span class="stub-tag"><slot /></span>' },
  ElAlert: { props: ['title'], template: '<div role="alert">{{ title }}</div>' },
  ElButton: { template: '<button type="button"><slot /></button>' },
  ElEmpty: { props: ['description'], template: '<div class="stub-empty">{{ description }}</div>' },
  ElCard: { template: '<div class="stub-card"><slot name="header" /><slot /></div>' },
  ElSelect: { template: '<div class="stub-select"><slot /></div>' },
  ElOption: true,
  ElInput: true,
  ElInputNumber: true,
  ElCheckbox: { template: '<label><slot /></label>' },
  ElCheckboxGroup: { template: '<div><slot /></div>' },
  ElRadioGroup: { template: '<div><slot /></div>' },
  ElRadioButton: { template: '<span><slot /></span>' },
  ElSwitch: {
    props: ['modelValue'],
    emits: ['change', 'update:modelValue'],
    template: '<button type="button" class="stub-switch" @click="$emit(\'change\', !modelValue)" />'
  },
  ElForm: { template: '<form><slot /></form>' },
  ElFormItem: { template: '<div><slot /></div>' }
};

describe('Calendar extracted helpers and components', () => {
  it('formats BJT timestamps, countdowns, and symbol-specific prices accurately', () => {
    const utcMs = Date.UTC(2026, 4, 1, 12, 30, 0);
    const bjtStr = toBjtInputString(utcMs);
    expect(bjtStr).toBe('2026-05-01 20:30:00');
    expect(bjtInputToUtcMs(bjtStr)).toBe(utcMs);

    expect(formatSymbolPrice(2345.678, 'XAUUSD')).toBe('2345.68');
    expect(formatSymbolPrice(155.1234, 'USDJPY')).toBe('155.123');
    expect(formatSymbolPrice(1.084567, 'EURUSD')).toBe('1.08457');
    expect(formatSymbolPrice(0, 'XAUUSD')).toBe('--');

    expect(formatCountdownMini(utcMs + 3 * 60_000, utcMs)).toContain('公布窗口期');
    expect(formatCountdownMini(utcMs + 90 * 60_000, utcMs)).toBe('1 小时 30 分后');
    expect(categoryLabel('NFP')).toBe('非农就业');
    expect(goldModeShort('DIRECT_GOLD')).toBe('高值利多金');
  });

  it('renders CalendarOutlookTab VPVR ladder and emits AI impact and chart navigation', async () => {
    const wrapper = mount(CalendarOutlookTab, {
      props: {
        selectedSymbol: 'XAUUSD',
        selectedEventId: 'ev-nfp',
        symbolOptions: ['XAUUSD', 'EURUSD'],
        symbolRelatedEvents: [
          { eventId: 'ev-nfp', eventName: 'US NFP', importance: 'HIGH', eventUtcMs: Date.UTC(2026, 4, 1, 12, 30) }
        ],
        outlook: {
          technicalBias: 'BULLISH',
          technicalBiasScore: 68,
          technicalBiasLabel: '偏多共振',
          overallAlignmentScore: 72,
          hasLiveIndicatorData: true,
          targetEvent: {
            eventId: 'ev-nfp',
            eventName: 'US Non-Farm Payrolls',
            currency: 'USD',
            importance: 'HIGH',
            eventUtcMs: Date.UTC(2026, 4, 1, 12, 30),
            forecast: '185K',
            previous: '190K',
            goldImpactMode: 'INVERSE_USD'
          },
          keyLevels: { vahResistance: 2380.5, pocPivot: 2360.2, livePrice: 2368.1, valSupport: 2342.8 },
          timeframeBreakdown: [
            {
              timeframe: 'H1',
              alpharsix: 'HIGH_VOL_TREND',
              dir: 'UP',
              emaAlignment: 'BULL_ALIGNED',
              rsi14: 61.5,
              macdHist: 0.42,
              bollSqueeze: false,
              bollWidthPct: 1.45
            }
          ],
          scenarios: [
            {
              key: 'bull',
              title: '数据不及预期',
              tone: 'bull',
              verdictTag: '利多黄金',
              trigger: 'NFP < 160K',
              analysis: '美元承压，黄金突破 H1 VAH。'
            }
          ]
        },
        aiNewsResult: null,
        aiLoading: false,
        simForm: { currency: 'USD', eventName: 'US CPI', actual: '', forecast: '' }
      },
      global: { stubs }
    });

    expect(wrapper.text()).toContain('2380.50');
    expect(wrapper.text()).toContain('US Non-Farm Payrolls');
    expect(wrapper.text()).toContain('数据不及预期');

    const buttons = wrapper.findAll('button');
    await buttons.find((b) => b.text().includes('AI 语义冲击深度评估'))!.trigger('click');
    await buttons.find((b) => b.text().includes('看 H1 K线'))!.trigger('click');
    expect(wrapper.emitted('run-ai-impact')).toHaveLength(1);
    expect(wrapper.emitted('jump-chart')?.[0]).toEqual(['XAUUSD', 'H1']);
  });

  it('renders CalendarEventsTableTab row count', () => {
    const wrapper = mount(CalendarEventsTableTab, {
      props: {
        events: [
          { eventId: 'e1', eventName: 'US CPI', currency: 'USD', importance: 'HIGH', eventUtcMs: Date.now() + 3600_000 }
        ],
        nowMs: Date.now(),
        goldOnlyFilter: true,
        timeScope: 'upcoming',
        catFilter: 'ALL',
        impFilter: 'ALL',
        searchText: ''
      },
      global: { stubs }
    });
    expect(wrapper.get('.stub-table').attributes('data-count')).toBe('1');
  });
});

describe('Alerts extracted tab components', () => {
  const baseForm: AlertFormState = {
    enabled: true,
    cooldownSec: 300,
    minSeverity: 'INFO',
    monitoredSymbols: ['XAUUSD'],
    monitoredTimeframes: ['M15', 'H1'],
    enableEmaCross: true,
    enableMacdCross: true,
    enableRsiExtreme: true,
    enableKdjCross: true,
    enableBollBreakout: true,
    enableBollSqueeze: true,
    enablePocBreakout: true,
    enableVolumeSpike: true,
    enableAlpharsixResonance: true,
    enableCapitalBomb: true,
    enableKeyLevelBreakout: true,
    enableLiquiditySweep: true,
    keyLevelMinStrength: 45,
    quietHoursEnabled: false,
    quietHoursStartBjt: 1,
    quietHoursEndBjt: 7,
    quietHoursAllowHigh: true,
    webhookEnabled: true,
    webhookUrl: ''
  };

  it('renders AlertRulesConfigTab webhook summary and emits navigation and chime actions', async () => {
    expect(customCondLabel('PRICE_ABOVE')).toBe('价格上破');

    const wrapper = mount(AlertRulesConfigTab, {
      props: {
        form: baseForm,
        webhookChannels: [{ id: 'ch-1', name: '企微值班', provider: 'WECHAT_WORK', enabled: true }],
        alertPopupEnabled: true,
        alertSoundEnabled: true,
        desktopNotifyEnabled: false
      },
      global: { stubs }
    });

    expect(wrapper.text()).toContain('企微值班');
    const buttons = wrapper.findAll('button');
    await buttons.find((b) => b.text().includes('试听'))!.trigger('click');
    await buttons.find((b) => b.text().includes('去管理 Webhook 通道'))!.trigger('click');
    expect(wrapper.emitted('test-chime')).toHaveLength(1);
    expect(wrapper.emitted('manage-webhooks')).toHaveLength(1);
  });

  it('renders AlertHistoryLogTab and AlertQualityTab accurately', async () => {
    const historyWrapper = mount(AlertHistoryLogTab, {
      props: {
        alerts: [{ alertId: 'a1', symbol: 'XAUUSD', timeframe: 'M15', severity: 'HIGH', title: 'EMA金叉' }],
        alertStates: {},
        logSymbolOptions: ['XAUUSD'],
        logSym: 'ALL',
        logTf: 'ALL',
        logSev: 'ALL',
        logCat: 'ALL',
        logKeyword: '',
        logOnlyMonitored: true,
        unreadAlertCount: 2
      },
      global: { stubs }
    });

    expect(historyWrapper.get('.stub-table').attributes('data-count')).toBe('1');
    await historyWrapper.findAll('button').find((b) => b.text().includes('全部标为已读'))!.trigger('click');
    expect(historyWrapper.emitted('mark-all-read')).toHaveLength(1);

    const emptyQuality = mount(AlertQualityTab, {
      props: { qualityReport: null },
      global: { stubs }
    });
    expect(emptyQuality.get('.stub-empty').text()).toContain('尚无已评估');

    const filledQuality = mount(AlertQualityTab, {
      props: {
        qualityReport: {
          totalAlertsEvaluated: 40,
          overallWinRate: 0.625,
          overallAlignedWinRate: 0.7,
          overallUnalignedWinRate: 0.45,
          byAlertType: [
            {
              alertType: 'EMA_CROSS',
              category: 'TREND',
              evaluatedCount: 40,
              winRate: 0.625,
              avgForwardRetAtr: 0.42,
              avgMfeAtr: 1.35,
              avgMaeAtr: 0.61,
              alignedCount: 25,
              unalignedCount: 15,
              alignedWinRate: 0.7,
              alpharsixFilterLift: 0.25,
              qualityGrade: 'A'
            }
          ]
        }
      },
      global: { stubs }
    });
    expect(filledQuality.text()).toContain('62.5%');
    expect(filledQuality.text()).toContain('25.0 pp');
    expect(filledQuality.get('.stub-table').attributes('data-count')).toBe('1');
  });
});
