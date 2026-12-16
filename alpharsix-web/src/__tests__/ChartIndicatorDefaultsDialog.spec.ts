import { flushPromises, mount, type VueWrapper } from '@vue/test-utils';
import { createPinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ChartIndicatorDefaultsDialog from '@/components/chart/ChartIndicatorDefaultsDialog.vue';
import { sanitizeChartIndicatorPrefs } from '@/config/chartIndicators';
import { apiRequest } from '@/api/client';

vi.mock('@/api/client', () => ({ apiRequest: vi.fn() }));
vi.mock('element-plus', () => ({ ElMessage: { success: vi.fn() } }));

const api = vi.mocked(apiRequest);
function openDialog(): VueWrapper {
  return mount(ChartIndicatorDefaultsDialog, {
    props: { modelValue: true, current: { ...sanitizeChartIndicatorPrefs({ subMode: 'RSI' }), candleWindow: 95 } },
    global: {
      plugins: [createPinia()],
      stubs: {
        ElDialog: { template: '<section><slot /><slot name="footer" /></section>' },
        ElButton: { template: '<button><slot /></button>' },
      },
    },
  });
}

describe('chart defaults dialog', () => {
  let dialog: VueWrapper;
  const button = (label: string) => {
    const target = dialog.findAll('button').find(b => b.text() === label);
    if (!target) throw new Error('Missing button: ' + label);
    return target;
  };

  beforeEach(() => {
    localStorage.clear();
    api.mockReset();
    dialog = openDialog();
  });
  afterEach(() => dialog.unmount());

  it('copies indicators, keeps the draft window for a custom zoom, and saves without applying when unchecked', async () => {
    await dialog.get('input[name="default-candle-window"][value="120"]').setValue(true);
    await button('套用当前图表').trigger('click');
    expect((dialog.get('input[value="RSI"]').element as HTMLInputElement).checked).toBe(true);
    expect((dialog.get('input[name="default-candle-window"][value="120"]').element as HTMLInputElement).checked).toBe(true);
    await dialog.get('.apply-now input').setValue(false);
    const saved = sanitizeChartIndicatorPrefs({ subMode: 'RSI', candleWindow: 120 });
    api.mockResolvedValue({ saved: true, chartIndicatorsConfigured: true, chartIndicators: saved });
    await button('保存默认配置').trigger('click');
    await flushPromises();
    expect(api).toHaveBeenCalledExactlyOnceWith('/ui/preferences', 'PUT', { chartIndicators: saved });
    expect(dialog.emitted('saved')).toEqual([[saved]]);
    expect(dialog.emitted('apply')).toBeUndefined();
    expect(dialog.emitted('update:modelValue')).toEqual([[false]]);
  });

  it('keeps the dialog open after a failed save; a confirmed retry applies the defaults', async () => {
    api.mockRejectedValueOnce(new Error('HTTP 403'));
    await button('保存默认配置').trigger('click');
    await flushPromises();
    expect(dialog.get('[role="alert"]').text()).toContain('403');
    expect(dialog.emitted('saved')).toBeUndefined();
    expect(dialog.emitted('apply')).toBeUndefined();
    expect(dialog.emitted('update:modelValue')).toBeUndefined();

    const saved = sanitizeChartIndicatorPrefs();
    api.mockResolvedValueOnce({ saved: true, chartIndicatorsConfigured: true, chartIndicators: saved });
    await button('恢复系统默认').trigger('click');
    await button('保存默认配置').trigger('click');
    await flushPromises();
    expect(dialog.emitted('saved')).toEqual([[saved]]);
    expect(dialog.emitted('apply')).toEqual([[saved]]);
  });
});
