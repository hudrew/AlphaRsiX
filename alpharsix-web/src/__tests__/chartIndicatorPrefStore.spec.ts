// @vitest-environment happy-dom
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { apiRequest } from '@/api/client';
import { countActiveIndicators, sanitizeChartIndicatorPrefs } from '@/config/chartIndicators';
import { CHART_INDICATOR_STORAGE_KEY, useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';

vi.mock('@/api/client', () => ({ apiRequest: vi.fn() }));

const req = vi.mocked(apiRequest);
const custom = { overlays: { ema: true, ribbon: false }, subMode: 'RSI', candleWindow: 0 };

beforeEach(() => {
  req.mockReset();
  localStorage.clear();
  setActivePinia(createPinia());
});

describe('chart indicator defaults and presets', () => {
  it('provides 0-indicator system defaults and sanitizes malformed input', () => {
    const store = useChartIndicatorPrefStore();
    expect(countActiveIndicators(store.defaults)).toBe(0);
    expect(store.defaults.subMode).toBe('NONE');
    expect(store.defaults.candleWindow).toBe(60);
    expect(Object.keys(store.defaults.overlays)).toHaveLength(10);
    expect(Object.values(store.defaults.overlays).every((v) => v === false)).toBe(true);

    expect(sanitizeChartIndicatorPrefs({
      overlays: { ema: 'false', vwap: true, unknown: true }, subMode: 'invalid', candleWindow: 999,
    })).toEqual(sanitizeChartIndicatorPrefs({ overlays: { vwap: true } }));
    expect(sanitizeChartIndicatorPrefs({ candleWindow: '120' }).candleWindow).toBe(60);

    const fresh = store.resetToSystemDefaults();
    fresh.overlays.ema = true;
    expect(store.defaults.overlays.ema).toBe(false);
  });

  it('uses its cache until GET responds, and clears obsolete cache after server rollback', async () => {
    localStorage.setItem(CHART_INDICATOR_STORAGE_KEY, JSON.stringify({
      chartIndicatorsConfigured: true, chartIndicators: { candleWindow: 240 },
    }));
    const store = useChartIndicatorPrefStore();
    expect(store.defaults.candleWindow).toBe(240);
    req.mockResolvedValueOnce({ chartIndicatorsConfigured: true, chartIndicators: custom, chartPresets: [] });
    expect(await store.loadFromServer()).toBe(true);
    expect(store.defaults).toEqual(sanitizeChartIndicatorPrefs(custom));
    req.mockRejectedValueOnce(new Error('offline'));
    expect(await store.loadFromServer()).toBe(false);
    expect(store.defaults.candleWindow).toBe(0);
    req.mockResolvedValueOnce({ chartIndicatorsConfigured: false, chartPresets: [] });
    await store.loadFromServer();
    expect(store.configured).toBe(false);
    expect(store.defaults.candleWindow).toBe(60);
    expect(store.defaults.subMode).toBe('NONE');
  });

  it('sends only the chart partition, and a rejected save never updates the known default', async () => {
    const store = useChartIndicatorPrefStore();
    req.mockResolvedValueOnce({ saved: true, chartIndicatorsConfigured: true, chartIndicators: custom });
    expect(await store.saveDefaults(custom)).toEqual({ savedToServer: true });
    expect(req).toHaveBeenCalledWith('/ui/preferences', 'PUT', { chartIndicators: sanitizeChartIndicatorPrefs(custom) });
    const cached = localStorage.getItem(CHART_INDICATOR_STORAGE_KEY);
    req.mockRejectedValueOnce(new Error('HTTP 403'));
    expect(await store.saveDefaults({ candleWindow: 240 })).toMatchObject({ savedToServer: false, error: expect.stringContaining('403') });
    expect(store.defaults.candleWindow).toBe(0);
    expect(localStorage.getItem(CHART_INDICATOR_STORAGE_KEY)).toBe(cached);
  });

  it('saves, hydrates, and deletes named chart presets with server confirmation', async () => {
    const store = useChartIndicatorPrefStore();
    req.mockImplementationOnce(async (_path, _method, body) => ({
      saved: true,
      chartPresets: (body as { chartPresets: unknown[] }).chartPresets,
    }));
    const saved = await store.savePreset('黄金早盘', sanitizeChartIndicatorPrefs(custom));
    expect(saved.savedToServer).toBe(true);
    expect(store.presets).toHaveLength(1);
    expect(store.presets[0].name).toBe('黄金早盘');
    expect(store.presets[0].prefs.subMode).toBe('RSI');

    const id = store.presets[0].id;
    req.mockRejectedValueOnce(new Error('HTTP 500'));
    const failedDel = await store.deletePreset(id);
    expect(failedDel.savedToServer).toBe(false);
    expect(store.presets).toHaveLength(1);

    req.mockResolvedValueOnce({ saved: true, chartPresets: [] });
    const okDel = await store.deletePreset(id);
    expect(okDel.savedToServer).toBe(true);
    expect(store.presets).toHaveLength(0);
  });

  it('ignores a GET that began before the newer successful save', async () => {
    const store = useChartIndicatorPrefStore();
    let resolveOld!: (payload: unknown) => void;
    req.mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve; }));
    const stale = store.loadFromServer();
    req.mockResolvedValueOnce({ chartIndicatorsConfigured: true, chartIndicators: custom });
    await store.saveDefaults(custom);
    resolveOld({ chartIndicatorsConfigured: true, chartIndicators: { candleWindow: 120 } });
    expect(await stale).toBe(false);
    expect(store.defaults.candleWindow).toBe(0);
  });
});
