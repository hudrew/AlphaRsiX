import { defineStore } from 'pinia';
import { ref } from 'vue';
import { apiRequest } from '@/api/client';
import { sanitizeChartIndicatorPrefs } from '@/config/chartIndicators';

export const CHART_INDICATOR_STORAGE_KEY = 'alpharsix_chart_indicator_defaults_v1';
interface ChartPreferencesPayload {
  saved?: boolean;
  chartIndicatorsConfigured?: boolean;
  chartIndicators?: unknown;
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
  const saving = ref(false);
  let generation = 0;
  let refreshAfterSave = false;

  function applyServer(payload: ChartPreferencesPayload) {
    configured.value = payload.chartIndicatorsConfigured === true;
    defaults.value = sanitizeChartIndicatorPrefs(configured.value ? payload.chartIndicators : undefined);
    try {
      localStorage.setItem(CHART_INDICATOR_STORAGE_KEY, JSON.stringify({
        chartIndicatorsConfigured: configured.value,
        chartIndicators: defaults.value,
      }));
    } catch { /* Persistence is server-side; browser storage can be unavailable. */ }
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

  async function saveDefaults(next: unknown): Promise<{savedToServer: boolean; error?: string}> {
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
      return { savedToServer: false, error: detail
        ? '无法保存到服务端：' + detail
        : '无法保存到服务端，请检查网络、登录状态及权限后重试。' };
    } finally {
      saving.value = false;
      if (refreshAfterSave) {
        refreshAfterSave = false;
        void loadFromServer();
      }
    }
  }

  return {
    defaults, configured, saving, loadFromServer, saveDefaults,
    resetToSystemDefaults: () => sanitizeChartIndicatorPrefs(),
  };
});
