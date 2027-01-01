import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import {
  filterMt5Positions,
  filterMt5Strategies,
  fmtMoney,
  fmtSignedMoney,
  fmtSignedNum,
  formatDuration,
  modeLabel,
  modeTagType,
  pnlClass,
  syncLabel,
  toMt5ErrorMessage
} from '@/components/mt5/mt5Formatters';
import Mt5StrategyMatrixTable from '@/components/mt5/Mt5StrategyMatrixTable.vue';
import Mt5ToolboxPane from '@/components/mt5/Mt5ToolboxPane.vue';
import Mt5TradingDialogs from '@/components/mt5/Mt5TradingDialogs.vue';
import type {
  Mt5OpenPosition,
  Mt5RiskFormState,
  Mt5StrategyFormState,
  Mt5TradingAccount,
  Mt5TradingStrategy
} from '@/components/mt5/types';

const sampleStrategies: Mt5TradingStrategy[] = [
  {
    strategyId: 'st-1',
    name: '黄金趋势突破',
    magicNumber: 1001,
    globalVarKey: 'ALPHARSIX_1001',
    symbol: 'XAUUSD',
    desiredMode: 'AUTO_ALPHARSIX',
    effectiveMode: 'ON',
    effectiveReason: 'H1 趋势放行',
    syncStatus: 'SYNCED',
    haltAutoPause: true,
    alpharsixTimeframe: 'H1',
    allowedAlpharsixs: ['HIGH_VOL_TREND', 'NORMAL_MOMENTUM'],
    floatingPnl: 125.5,
    openPositionsCount: 1,
    netLots: 0.2,
    todayRealizedPnl: 80.25,
    todayTrades: 3,
    todayWinRate: 66.7
  },
  {
    strategyId: 'st-2',
    name: '欧美区间均值回归',
    magicNumber: 2002,
    globalVarKey: 'ALPHARSIX_2002',
    symbol: 'EURUSD',
    desiredMode: 'PAUSE_NEW',
    effectiveMode: 'PAUSE_NEW',
    syncStatus: 'SYNCING',
    floatingPnl: -42.1,
    openPositionsCount: 2,
    netLots: -0.3,
    todayRealizedPnl: -15,
    todayTrades: 2
  }
];

const samplePositions: Mt5OpenPosition[] = [
  {
    ticket: 9001,
    symbol: 'XAUUSD',
    side: 'BUY',
    volume: 0.2,
    openPrice: 2350.1,
    currentPrice: 2356.3,
    sl: 2340,
    tp: 2370,
    strategyName: '黄金趋势突破',
    magicNumber: 1001,
    swap: -1.5,
    commission: -2.0,
    holdingSec: 3900,
    netPnl: 120.5,
    pips: 62.0,
    comment: 'breakout'
  },
  {
    ticket: 9002,
    symbol: 'EURUSD',
    side: 'SELL',
    volume: 0.3,
    openPrice: 1.085,
    currentPrice: 1.0864,
    sl: 0,
    tp: 0,
    strategyName: '欧美区间均值回归',
    magicNumber: 2002,
    holdingSec: 45,
    netPnl: -42.1,
    pips: -14.0
  }
];

const sampleAccount: Mt5TradingAccount = {
  accountId: 'DEMO_8888',
  accountMode: 'DEMO',
  online: true,
  currency: 'USD',
  balance: 10000,
  equity: 10078.4,
  margin: 500,
  freeMargin: 9578.4,
  marginLevel: 2015.68,
  floatingPnl: 78.4,
  todayRealizedPnl: 65.25,
  todayTotalPnl: 143.65,
  todayTrades: 5,
  todayWinRate: 60,
  todayWinCount: 3,
  todayLossCount: 2
};

describe('mt5Formatters pure helpers', () => {
  it('classifies pnl and formats money and signed numbers consistently', () => {
    expect(pnlClass(0.05)).toBe('pnl-pos');
    expect(pnlClass(-0.05)).toBe('pnl-neg');
    expect(pnlClass(0)).toBe('pnl-flat');
    expect(pnlClass(undefined)).toBe('pnl-flat');

    expect(fmtMoney(1234.5)).toBe('1,234.50');
    expect(fmtSignedMoney(12.345)).toBe('+12.35');
    expect(fmtSignedMoney(-5)).toBe('-5.00');
    expect(fmtSignedMoney(0)).toBe('0.00');
    expect(fmtSignedNum(0.25, 2)).toBe('+0.25');
    expect(fmtSignedNum(-1.5, 1)).toBe('-1.5');
  });

  it('formats durations across seconds, minutes, hours, and days', () => {
    expect(formatDuration(0)).toBe('0s');
    expect(formatDuration(59)).toBe('59s');
    expect(formatDuration(125)).toBe('2m');
    expect(formatDuration(3660)).toBe('1h 1m');
    expect(formatDuration(90000)).toBe('1d 1h');
  });

  it('maps modes, tag types, sync statuses, and errors', () => {
    expect(modeLabel('ON')).toBe('运行中');
    expect(modeLabel('PAUSE_NEW')).toBe('只平不开');
    expect(modeLabel('OFF')).toBe('已关闭');
    expect(modeTagType('ON')).toBe('success');
    expect(modeTagType('PAUSE_NEW')).toBe('warning');
    expect(modeTagType('OFF')).toBe('danger');
    expect(syncLabel('SYNCED')).toBe('已同步');
    expect(syncLabel('SYNCING')).toBe('同步中…');
    expect(syncLabel('UNBOUND')).toBe('待上报');
    expect(syncLabel('OFFLINE')).toBe('离线');
    expect(toMt5ErrorMessage(new Error('bridge timeout'))).toBe('bridge timeout');
    expect(toMt5ErrorMessage('plain err')).toBe('plain err');
  });

  it('filters strategies by keyword across name, symbol, and magic number', () => {
    expect(filterMt5Strategies(sampleStrategies, '')).toHaveLength(2);
    expect(filterMt5Strategies(sampleStrategies, 'xau')).toHaveLength(1);
    expect(filterMt5Strategies(sampleStrategies, '2002')[0].strategyId).toBe('st-2');
    expect(filterMt5Strategies(sampleStrategies, '突破')[0].strategyId).toBe('st-1');
  });

  it('filters positions by strategy magic, symbol, and side', () => {
    expect(filterMt5Positions(samplePositions, 'ALL', 'ALL', 'ALL')).toHaveLength(2);
    expect(filterMt5Positions(samplePositions, '1001', 'ALL', 'ALL')).toHaveLength(1);
    expect(filterMt5Positions(samplePositions, 'ALL', 'EURUSD', 'SELL')).toHaveLength(1);
    expect(filterMt5Positions(samplePositions, 'ALL', 'EURUSD', 'BUY')).toHaveLength(0);
  });
});

describe('MT5 extracted components', () => {
  it('mounts Mt5StrategyMatrixTable without runtime errors', () => {
    const wrapper = mount(Mt5StrategyMatrixTable, {
      props: {
        strategies: sampleStrategies,
        switchingId: ''
      },
      global: {
        stubs: {
          ElTable: { props: ['data'], template: '<div class="stub-table" :data-count="data.length"><slot /></div>' },
          ElTableColumn: true,
          ElTag: true,
          ElRadioGroup: true,
          ElRadioButton: true,
          ElButton: true
        }
      }
    });
    expect(wrapper.get('.stub-table').attributes('data-count')).toBe('2');
  });

  it('renders Mt5ToolboxPane trade summary strip and emits filter resets', async () => {
    const wrapper = mount(Mt5ToolboxPane, {
      props: {
        toolboxTab: 'trade',
        filteredPositions: [samplePositions[0]],
        totalPositionsCount: 2,
        strategies: sampleStrategies,
        positionSymbols: ['XAUUSD', 'EURUSD'],
        posStrategyFilter: '1001',
        posSymbolFilter: 'XAUUSD',
        posSideFilter: 'ALL',
        activeAccount: sampleAccount,
        currency: 'USD',
        maxDailyLossUsd: 500,
        symbolExposure: [],
        closedDeals: [],
        auditLog: []
      },
      global: {
        stubs: {
          ElTable: true,
          ElTableColumn: true,
          ElSelect: true,
          ElOption: true,
          ElTag: {
            props: ['closable'],
            emits: ['close'],
            template: '<button class="filter-tag" @click="$emit(\'close\')"><slot /></button>'
          }
        }
      }
    });

    expect(wrapper.text()).toContain('持仓明细 1 / 2');
    expect(wrapper.text()).toContain('10,000.00');
    expect(wrapper.text()).toContain('2015.7%');
    expect(wrapper.text()).toContain('日亏红线: -500');

    const tags = wrapper.findAll('.filter-tag');
    expect(tags).toHaveLength(2);
    await tags[0].trigger('click');
    await tags[1].trigger('click');
    expect(wrapper.emitted('update:posSymbolFilter')?.[0]).toEqual(['ALL']);
    expect(wrapper.emitted('update:posStrategyFilter')?.[0]).toEqual(['ALL']);
  });

  it('renders Mt5TradingDialogs and emits submit events', async () => {
    const strategyForm: Mt5StrategyFormState = {
      name: '黄金突破',
      magicNumber: 1005,
      symbol: 'XAUUSD',
      accountId: '',
      desiredMode: 'ON',
      haltAutoPause: true,
      alpharsixTimeframe: 'H1',
      allowedAlpharsixs: ['HIGH_VOL_TREND'],
      dailyLossLimitUsd: 200,
      notes: ''
    };
    const riskForm: Mt5RiskFormState = {
      maxDailyLossUsd: 500,
      maxDailyLossPct: 2,
      autoPauseOnDailyLoss: true,
      heartbeatTimeoutSec: 12,
      bridgeToken: ''
    };

    const wrapper = mount(Mt5TradingDialogs, {
      props: {
        strategyDialogOpen: true,
        editingStrategyId: null,
        strategyForm,
        availableSymbols: ['XAUUSD', 'EURUSD'],
        savingStrategy: false,
        riskDialogOpen: true,
        riskForm,
        savingGlobal: false
      },
      global: {
        stubs: {
          ElDialog: {
            props: ['modelValue', 'title'],
            template: '<section v-if="modelValue"><h4>{{ title }}</h4><slot /><slot name="footer" /></section>'
          },
          ElForm: { template: '<form><slot /></form>' },
          ElFormItem: { template: '<div><slot /></div>' },
          ElInput: true,
          ElInputNumber: true,
          ElSelect: true,
          ElOption: true,
          ElCheckboxGroup: true,
          ElCheckbox: true,
          ElSwitch: true,
          ElButton: { template: '<button type="button"><slot /></button>' }
        }
      }
    });

    expect(wrapper.text()).toContain('新增 MT5 策略映射');
    expect(wrapper.text()).toContain('MT5 全局风控与心跳参数设置');

    const saveStrategyBtn = wrapper.findAll('button').find((b) => b.text() === '保存映射');
    const saveRiskBtn = wrapper.findAll('button').find((b) => b.text() === '保存风控配置');
    expect(saveStrategyBtn).toBeDefined();
    expect(saveRiskBtn).toBeDefined();

    await saveStrategyBtn!.trigger('click');
    await saveRiskBtn!.trigger('click');
    expect(wrapper.emitted('submit-strategy')).toHaveLength(1);
    expect(wrapper.emitted('submit-risk')).toHaveLength(1);
  });
});
