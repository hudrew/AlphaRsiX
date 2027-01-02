import { defineStore } from 'pinia';
import { ref } from 'vue';
import { apiRequest } from '@/api/client';
import {
  MAX_CHART_PRESETS,
  sanitizeChartIndicatorPrefs,
  sanitizeChartIndicatorPresets,
  type ChartIndicatorPrefs,
  type ChartIndicatorPreset,
} from '@/config/chartIndicators';

export const CHART_INDICATOR_STORAGE_KEY = 'alpharsix_chart_indicator_defaults_v1';

interface ChartPreferencesPayload {
  saved?: boolean;
  chartIndicatorsConfigured?: boolean;
  chartIndicators?: unknown;
  chartPresets?: unknown;
}

function cachedPrefs(): ChartPreferencesPayload {
  try {
    const raw = localStorage.getItem(CHART_INDICATOR_STORAGE_KEY);
    return raw ? JSON.parse(raw) ?? {} : {};
  } catch {
    return {};
  }
}

export const useChartIndicatorPrefStore = defineStore('chartIndicatorPref', () => {
  const cached = cachedPrefs();
  const defaults = ref(sanitizeChartIndicatorPrefs(cached.chartIndicators));
  const configured = ref(cached.chartIndicatorsConfigured === true);
  const presets = ref<ChartIndicatorPreset[]>(sanitizeChartIndicatorPresets(cached.chartPresets));
  const saving = ref(false);
  let generation = 0;
  let refreshAfterSave = false;

  function persistCache() {
    try {
      localStorage.setItem(CHART_INDICATOR_STORAGE_KEY, JSON.stringify({
        chartIndicatorsConfigured: configured.value,
        chartIndicators: defaults.value,
        chartPresets: presets.value,
      }));
    } catch { /* Persistence is server-side; browser storage can be unavailable. */ }
  }

  function applyServer(payload: ChartPreferencesPayload) {
    configured.value = payload.chartIndicatorsConfigured === true;
    defaults.value = sanitizeChartIndicatorPrefs(configured.value ? payload.chartIndicators : undefined);
    if ('chartPresets' in payload) {
      presets.value = sanitizeChartIndicatorPresets(payload.chartPresets);
    }
    persistCache();
  }

  async function loadFromServer(): Promise<boolean> {
    if (saving.value) {
      refreshAfterSave = true;
      return false;
    }
    const request = ++generation;
    try {
      const res = await apiRequest<ChartPreferencesPayload>('/ui/preferences');
      if (request !== generation || !res) return false;
      applyServer(res);
      return true;
    } catch {
      return false;
    }
  }

  async function saveDefaults(next: unknown): Promise<{ savedToServer: boolean; error?: string }> {
    if (saving.value) return { savedToServer: false, error: '正在保存，请稍候。' };
    ++generation;
    saving.value = true;
    try {
      const chartIndicators = sanitizeChartIndicatorPrefs(next);
      const res = await apiRequest<ChartPreferencesPayload>('/ui/preferences', 'PUT', { chartIndicators });
      if (res?.chartIndicatorsConfigured !== true || res.saved === false) {
        return { savedToServer: false, error: '服务端未确认保存。' };
      }
      applyServer(res);
      return { savedToServer: true };
    } catch (err: unknown) {
      const detail = err instanceof Error ? err.message : '';
      return {
        savedToServer: false,
        error: detail
          ? '无法保存到服务端：' + detail
          : '无法保存到服务端，请检查网络、登录状态及权限后重试。',
      };
    } finally {
      saving.value = false;
      if (refreshAfterSave) {
        refreshAfterSave = false;
        void loadFromServer();
      }
    }
  }

  async function persistPresets(nextList: ChartIndicatorPreset[]): Promise<{ savedToServer: boolean; error?: string }> {
    if (saving.value) return { savedToServer: false, error: '正在保存，请稍候。' };
    ++generation;
    saving.value = true;
    try {
      const chartPresets = sanitizeChartIndicatorPresets(nextList).map(({ id, name, prefs }) => ({ id, name, prefs }));
      const res = await apiRequest<ChartPreferencesPayload>('/ui/preferences', 'PUT', { chartPresets });
      if (!res || res.saved === false || !Array.isArray(res.chartPresets)) {
        return { savedToServer: false, error: '服务端未确认保存模板。' };
      }
      presets.value = sanitizeChartIndicatorPresets(res.chartPresets);
      persistCache();
      return { savedToServer: true };
    } catch (err: unknown) {
      const detail = err instanceof Error ? err.message : '';
      return {
        savedToServer: false,
        error: detail
          ? '无法保存模板到服务端：' + detail
          : '无法保存模板到服务端，请检查网络、登录状态及权限后重试。',
      };
    } finally {
      saving.value = false;
      if (refreshAfterSave) {
        refreshAfterSave = false;
        void loadFromServer();
      }
    }
  }

  async function savePreset(name: string, prefs: ChartIndicatorPrefs): Promise<{ savedToServer: boolean; preset?: ChartIndicatorPreset; error?: string }> {
    const trimmed = name.trim();
    if (!trimmed) return { savedToServer: false, error: '请输入模板名称。' };
    if (trimmed.length > 40) return { savedToServer: false, error: '模板名称不能超过 40 个字符。' };
    const existing = presets.value.find((p) => p.name === trimmed);
    if (!existing && presets.value.length >= MAX_CHART_PRESETS) {
      return { savedToServer: false, error: `最多保存 ${MAX_CHART_PRESETS} 个自定义模板，请先删除旧模板。` };
    }
    const preset: ChartIndicatorPreset = {
      id: existing?.id ?? `preset-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
      name: trimmed,
      prefs: sanitizeChartIndicatorPrefs(prefs),
    };
    const nextList = existing
      ? presets.value.map((p) => (p.id === existing.id ? preset : p))
      : [...presets.value, preset];
    const result = await persistPresets(nextList);
    return result.savedToServer ? { savedToServer: true, preset } : result;
  }

  async function deletePreset(id: string): Promise<{ savedToServer: boolean; error?: string }> {
    const nextList = presets.value.filter((p) => p.id !== id);
    return persistPresets(nextList);
  }

  return {
    defaults,
    configured,
    presets,
    saving,
    loadFromServer,
    saveDefaults,
    savePreset,
    deletePreset,
    resetToSystemDefaults: () => sanitizeChartIndicatorPrefs(),
  };
});
