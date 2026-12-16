import { beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';

const { mockApiRequest } = vi.hoisted(() => ({
  mockApiRequest: vi.fn()
}));

vi.mock('@/api/client', () => ({
  apiRequest: mockApiRequest,
  loadJson: vi.fn(),
  TFS: ['MICRO', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1'],
  tfLabel: (tf: string) => tf
}));

import MacroWindBar from '@/components/MacroWindBar.vue';

describe('components/MacroWindBar.vue', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    setActivePinia(createPinia());
  });

  it('renders macro alpharsix badge, filters out GOLD_REF, and triggers force refresh', async () => {
    mockApiRequest
      .mockResolvedValueOnce({
        alpharsixCode: 'SAFE_HAVEN_BULL',
        alpharsixLabel: '避险共振偏多',
        stale: true,
        summary: '美元走弱叠加美债收益率下行',
        factors: [
          { code: 'DXY', name: '美元指数', yahooSymbol: 'DX-Y.NYB', ok: true, price: 103.45, changePct: -0.42, decimals: 2 },
          { code: 'US10Y', name: '美债10Y', yahooSymbol: '^TNX', ok: true, price: 4.18, changePct: -1.15, decimals: 2, unit: '%' },
          { code: 'GOLD_REF', name: '黄金参考', ok: true, price: 2650, changePct: 0.9 }
        ]
      })
      .mockResolvedValueOnce({
        alpharsixCode: 'USD_YIELD_PRESSURE',
        alpharsixLabel: '美元美债压制',
        stale: false,
        factors: []
      });

    const wrapper = mount(MacroWindBar, {
      global: {
        stubs: {
          'el-tag': { template: '<span class="stub-tag"><slot /></span>' },
          'el-tooltip': { template: '<span class="stub-tooltip"><slot /></span>' },
          'el-button': {
            emits: ['click'],
            template: '<button class="stub-btn" @click="$emit(\'click\')"><slot /></button>'
          }
        }
      }
    });

    await flushPromises();

    expect(mockApiRequest).toHaveBeenCalledWith('/macro/context', 'GET');
    expect(wrapper.find('.mw-badge').classes()).toContain('bull');
    expect(wrapper.text()).toContain('宏观风向 · 避险共振偏多');
    expect(wrapper.text()).toContain('缓存降级');
    expect(wrapper.findAll('.mw-item')).toHaveLength(2);
    expect(wrapper.text()).toContain('103.45');
    expect(wrapper.text()).toContain('4.18%');
    expect(wrapper.text()).not.toContain('黄金参考');

    await wrapper.find('.stub-btn').trigger('click');
    await flushPromises();

    expect(mockApiRequest).toHaveBeenLastCalledWith('/macro/refresh', 'POST');
    expect(wrapper.find('.mw-badge').classes()).toContain('bear');
  });
});
