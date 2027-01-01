import { mount } from '@vue/test-utils';
import { describe, expect, it } from 'vitest';
import MacroCalendarSourcesTab from '@/components/external-sources/MacroCalendarSourcesTab.vue';
import ProxyConfigTab from '@/components/external-sources/ProxyConfigTab.vue';
import WebhookChannelsTab from '@/components/external-sources/WebhookChannelsTab.vue';
import type {
  CalendarSourceItem,
  MacroSourceItem,
  ProxyFormState,
  ProxyOverview,
  WebhookChannelItem
} from '@/components/external-sources/types';

const commonStubs = {
  ElTable: { props: ['data'], template: '<div class="stub-table" :data-count="data?.length ?? 0"><slot /></div>' },
  ElTableColumn: true,
  ElTag: { template: '<span class="stub-tag"><slot /></span>' },
  ElAlert: { props: ['title'], template: '<div role="alert">{{ title }}</div>' },
  ElButton: { template: '<button type="button"><slot /></button>' },
  ElSwitch: {
    props: ['modelValue'],
    emits: ['change', 'update:modelValue'],
    template: '<button type="button" class="stub-switch" @click="$emit(\'change\', !modelValue)" />'
  },
  ElRadioGroup: {
    props: ['modelValue'],
    emits: ['update:modelValue'],
    template: '<div class="stub-radio-group"><slot /></div>'
  },
  ElRadioButton: { template: '<span class="stub-radio"><slot /></span>' },
  ElSelect: { template: '<div class="stub-select"><slot /></div>' },
  ElOption: true,
  ElDescriptions: { template: '<div class="stub-descriptions"><slot /></div>' },
  ElDescriptionsItem: { props: ['label'], template: '<div class="stub-desc-item"><span>{{ label }}</span><slot /></div>' },
  ElForm: { template: '<form><slot /></form>' },
  ElFormItem: { template: '<div><slot /></div>' },
  ElInput: true,
  ElInputNumber: true,
  ElDivider: true
};

describe('ExternalSources extracted tabs', () => {
  it('renders MacroCalendarSourcesTab with macro and calendar counts and emits dialog and policy actions', async () => {
    const macroSources: MacroSourceItem[] = [
      {
        id: 'stooq',
        name: 'Stooq CSV',
        type: 'STOOQ_CSV',
        enabled: true,
        priority: 1,
        baseUrl: 'https://stooq.com/q/l/',
        timeoutSec: 10
      }
    ];
    const calendarSources: CalendarSourceItem[] = [
      {
        id: 'ff',
        name: 'ForexFactory',
        type: 'FOREX_FACTORY_XML',
        enabled: true,
        priority: 1,
        urls: ['https://nfs.faireconomy.media/ff_calendar_thisweek.xml'],
        timeoutSec: 10
      }
    ];

    const wrapper = mount(MacroCalendarSourcesTab, {
      props: {
        macroPolicy: { autoSwitchEnabled: true, cacheTtlSec: 180 },
        calendarPolicy: { autoSwitchEnabled: true, fallbackToSeedOnFailure: true },
        macroSources,
        calendarSources,
        savingMacroPolicy: false,
        refreshingMacro: false,
        savingCalPolicy: false,
        syncingCal: false,
        probingKey: ''
      },
      global: { stubs: commonStubs }
    });

    const tables = wrapper.findAll('.stub-table');
    expect(tables).toHaveLength(2);
    expect(tables[0].attributes('data-count')).toBe('1');
    expect(tables[1].attributes('data-count')).toBe('1');

    const buttons = wrapper.findAll('button');
    await buttons.find((b) => b.text().includes('新增宏观源'))!.trigger('click');
    await buttons.find((b) => b.text().includes('新增日历源'))!.trigger('click');
    await buttons.find((b) => b.text().includes('立即刷新宏观因子'))!.trigger('click');
    await buttons.find((b) => b.text().includes('立即同步日历'))!.trigger('click');

    expect(wrapper.emitted('open-macro-dialog')?.[0]).toEqual([null]);
    expect(wrapper.emitted('open-calendar-dialog')?.[0]).toEqual([null]);
    expect(wrapper.emitted('refresh-macro')).toHaveLength(1);
    expect(wrapper.emitted('sync-calendar')).toHaveLength(1);
  });

  it('shows DEGRADED persistence alert in WebhookChannelsTab and emits failover and open-dialog actions', async () => {
    const channels: WebhookChannelItem[] = [
      {
        id: 'wx-1',
        name: '企微值班群',
        provider: 'WECHAT_WORK',
        enabled: true,
        url: 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=***'
      }
    ];

    const wrapper = mount(WebhookChannelsTab, {
      props: {
        channels,
        notifyOnDataSourceFailover: true,
        notificationPersistence: {
          mode: 'SQLITE',
          healthStatus: 'DEGRADED',
          durableDatabase: false,
          warnings: ['当前使用本地文件降级存储']
        },
        probingKey: ''
      },
      global: { stubs: commonStubs }
    });

    expect(wrapper.get('[role="alert"]').text()).toContain('通知配置持久化降级警告');
    expect(wrapper.get('[role="alert"]').text()).toContain('当前使用本地文件降级存储');
    expect(wrapper.get('.stub-table').attributes('data-count')).toBe('1');

    await wrapper.get('.stub-switch').trigger('click');
    expect(wrapper.emitted('toggle-failover')?.[0]).toEqual([false]);

    const addBtn = wrapper.findAll('button').find((b) => b.text().includes('新增 Webhook 通道'));
    await addBtn!.trigger('click');
    expect(wrapper.emitted('open-dialog')?.[0]).toEqual([null]);
  });

  it('renders ProxyConfigTab runtime overview with pool nodes and emits save and test actions', async () => {
    const proxyForm: ProxyFormState = {
      mode: 'CUSTOM',
      proxyUrl: 'http://127.0.0.1:7890',
      proxyPoolText: 'http://127.0.0.1:7890\nhttp://127.0.0.1:7891',
      autoFailoverProxy: true,
      fallbackDirectOnProxyFailure: false,
      noProxyText: 'localhost, 127.0.0.1',
      connectTimeoutSec: 8,
      testUrl: 'https://api.binance.com/api/v3/ping'
    };

    const proxyOverview: ProxyOverview = {
      mode: 'CUSTOM',
      effectiveProxyUrl: 'http://127.0.0.1:7890',
      envHttpProxy: '',
      poolStatus: [
        { url: 'http://127.0.0.1:7890', healthy: true, active: true, lastLatencyMs: 42 },
        { url: 'http://127.0.0.1:7891', healthy: true, active: false, lastLatencyMs: 68 }
      ],
      lastTest: { ok: true, latencyMs: 42, message: 'HTTP 200 OK' }
    };

    const wrapper = mount(ProxyConfigTab, {
      props: {
        proxyForm,
        proxyOverview,
        savingProxy: false,
        testingProxy: false
      },
      global: { stubs: commonStubs }
    });

    expect(wrapper.text()).toContain('http://127.0.0.1:7890');
    expect(wrapper.text()).toContain('http://127.0.0.1:7891');
    expect(wrapper.text()).toContain('连通正常');

    const buttons = wrapper.findAll('button');
    await buttons.find((b) => b.text().includes('保存并热生效'))!.trigger('click');
    await buttons.find((b) => b.text().includes('测试代理连通性'))!.trigger('click');

    expect(wrapper.emitted('save')).toHaveLength(1);
    expect(wrapper.emitted('test')).toHaveLength(1);
  });
});
