import { defineStore } from 'pinia';
import { ref, computed, watch } from 'vue';
import { ElMessage, ElNotification } from 'element-plus';
import { apiRequest, fetchDataJson } from '@/api/client';
import { dashboardAsset } from '@/utils/dashboardPublication';
import { useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';
import { useFavoriteMenuStore } from '@/stores/favoriteMenuStore';

function readBoolPref(key: string, fallback: boolean): boolean {
  try {
    const raw = window.localStorage.getItem(key);
    if (raw === null) return fallback;
    return raw === 'true';
  } catch {
    return fallback;
  }
}

function writeBoolPref(key: string, value: boolean) {
  try {
    window.localStorage.setItem(key, value ? 'true' : 'false');
  } catch {}
}

function severityRank(sev?: string): number {
  const s = String(sev || 'INFO').toUpperCase();
  if (s === 'HIGH') return 2;
  if (s === 'MEDIUM') return 1;
  return 0;
}

export const useAlpharsixStore = defineStore('alpharsix', () => {
  const apiOnline = ref(false);
  const sysStatus = ref<any>(null);
  const systemStatusState = ref<'UNCHECKED' | 'REACHABLE' | 'UNREACHABLE' | 'UNAUTHORIZED'>('UNCHECKED');
  const systemStatusCheckedAt = ref<number | null>(null);
  let systemStatusInFlight: Promise<void> | undefined;
  const manifest = ref<any>(null);
  const matrixData = ref<any>(null);
  const indicatorRadar = ref<any>(null);
  const liveAlerts = ref<any[]>([]);
  const alertStates = ref<Record<string, any>>({});
  const alertQuality = ref<any>(null);
  const crossAnalytics = ref<any>(null);
  const customAlertRules = ref<any[]>([]);
  const alertConfig = ref<any>(null);
  const alertPersistence = ref<any>(null);
  const indicatorEngineEnabled = ref(true);
  const runs = ref<any[]>([]);
  const tasks = ref<any[]>([]);
  const instruments = ref<any[]>([]);
  const calendarEvents = ref<any[]>([]);
  const calendarMeta = ref<any>(null);
  const allAiAssessments = ref<Record<string, any[]>>({});
  const metricsCache = ref<Record<string, any>>({});

  // Live monitoring & auto-refresh state
  const datasetVersion = ref(0);
  const livePollSec = ref(15);
  const syncingLive = ref(false);
  const lastLiveSyncUtcMs = ref(0);
  const liveDatasetRefreshFailed = ref(false);
  let liveDatasetRequest = 0;
  let latestDatasetCommit = 0;
  let datasetPollPending = false;
  const sseConnected = ref(false);
  let sseSource: EventSource | null = null;

  // K-line data source management & real-time failover state
  const dataSourcesState = ref<any>(null);
  const switchingDataSource = ref(false);
  const checkingDataSources = ref(false);

  // MT5 strategy switch control & live PnL monitoring state
  const mt5Overview = ref<any>(null);
  const mt5SelectedAccountId = ref<string>('');
  const mt5Loading = ref(false);
  let mt5RefreshInFlight = false;

  // MT5 backtest & archive live SSE counters
  const mt5BtRunningCount = ref(0);
  const mt5BtVersion = ref(0);

  // Shared macro context & latest briefing summary cache (prevents redundant cross-view fetches)
  const macroContext = ref<any>(null);
  const macroLoading = ref(false);
  const macroRefreshFailed = ref(false);
  let macroFetchedAtMs = 0;
  const latestBriefing = ref<any>(null);

  // Real-time alert drawer & notification preferences (persisted in localStorage)
  const alertDrawerOpen = ref(false);
  const unreadAlertCount = ref(0);
  const alertPopupEnabled = ref(readBoolPref('mr_alert_popup', true));
  const alertSoundEnabled = ref(readBoolPref('mr_alert_sound', true));
  const desktopNotifyEnabled = ref(readBoolPref('mr_alert_desktop', false));

  watch(alertPopupEnabled, (v) => writeBoolPref('mr_alert_popup', v));
  watch(alertSoundEnabled, (v) => writeBoolPref('mr_alert_sound', v));
  watch(desktopNotifyEnabled, (v) => writeBoolPref('mr_alert_desktop', v));

  // Cross-view selection & global modals
  const selectedChartSymbol = ref('XAUUSD');
  const selectedChartTf = ref('MICRO');
  const selectedScoreSymbol = ref('XAUUSD');
  const selectedScoreTf = ref('MICRO');

  const aiDrawerOpen = ref(false);
  const newTaskDialogOpen = ref(false);
  const reportDialogOpen = ref(false);
  const reportTitle = ref('');
  const reportMarkdown = ref('');

  let pollTimer: number | null = null;
  let liveTimer: number | null = null;
  let sharedAudioCtx: AudioContext | null = null;
  let hadRunningTasks = false;
  let lastManifestStamp = '';
  let alertsBootstrapped = false;
  const MAX_SEEN_ALERTS = 500;
  const seenAlertIds = new Set<string>();

  function rememberAlertId(id: string) {
    if (!id) return;
    if (seenAlertIds.size >= MAX_SEEN_ALERTS) {
      const oldest = seenAlertIds.values().next().value;
      if (oldest !== undefined) seenAlertIds.delete(oldest);
    }
    seenAlertIds.add(id);
  }

  const activeSymbols = computed<string[]>(() =>
    (manifest.value?.symbols || []).map((s: any) => s.symbol)
  );

  const totalAiCount = computed(() =>
    Object.values(allAiAssessments.value).reduce((acc, list) => acc + list.length, 0)
  );

  const runningTaskCount = computed(() =>
    tasks.value.filter((t) => t.status === 'RUNNING' || t.status === 'QUEUED').length
  );

  const mt5ActiveAccount = computed(() => mt5Overview.value?.activeAccount || null);
  const mt5Online = computed(() => Boolean(mt5ActiveAccount.value?.online));
  const mt5OpenPositionsCount = computed(() => Number(mt5ActiveAccount.value?.openPositionsCount || 0));
  const mt5FloatingPnl = computed(() => Number(mt5ActiveAccount.value?.floatingPnl || 0));

  const imminent24hGoldCount = computed(() => {
    const now = Date.now();
    return calendarEvents.value.filter(
      (e) =>
        Array.isArray(e.affectedSymbols) &&
        e.affectedSymbols.includes('XAUUSD') &&
        String(e.importance).toUpperCase() === 'HIGH' &&
        e.eventUtcMs >= now - 1800_000 &&
        e.eventUtcMs <= now + 86_400_000
    ).length;
  });

  const upcomingGoldEvents = computed(() => {
    const now = Date.now();
    return calendarEvents.value
      .filter(
        (e) =>
          Array.isArray(e.affectedSymbols) &&
          e.affectedSymbols.includes('XAUUSD') &&
          e.eventUtcMs >= now - 3600_000
      )
      .sort((a, b) => a.eventUtcMs - b.eventUtcMs);
  });

  const nextMajorGoldEvent = computed(() => {
    const high = upcomingGoldEvents.value.find((e) => String(e.importance).toUpperCase() === 'HIGH');
    return high || upcomingGoldEvents.value[0] || null;
  });

  function isSymbolAlertEnabled(symbol: string): boolean {
    const cfg = alertConfig.value;
    if (!cfg) return true;
    if (cfg.enabled === false) return false;
    const list: string[] = Array.isArray(cfg.monitoredSymbols) ? cfg.monitoredSymbols : [];
    if (list.length === 0) return true;
    return list.includes(String(symbol || '').toUpperCase());
  }

  function isAlertMatchedByConfig(sig: any): boolean {
    if (sig?.category === 'CUSTOM_ALERT') return true;
    const cfg = alertConfig.value;
    if (!cfg) return true;
    if (cfg.enabled === false) return false;
    if (!isSymbolAlertEnabled(sig?.symbol)) return false;
    const tfs: string[] = Array.isArray(cfg.monitoredTimeframes) ? cfg.monitoredTimeframes : [];
    if (tfs.length > 0 && !tfs.includes(String(sig?.timeframe || '').toUpperCase())) return false;
    if (severityRank(sig?.severity) < severityRank(cfg.minSeverity)) return false;
    return true;
  }

  const activeLiveAlerts = computed(() =>
    liveAlerts.value.filter((a) => isAlertMatchedByConfig(a))
  );

  function playAlertChime(force = false) {
    if (!force && !alertSoundEnabled.value) return;
    try {
      const AudioCtx = window.AudioContext || (window as any).webkitAudioContext;
      if (!AudioCtx) return;
      if (!sharedAudioCtx || sharedAudioCtx.state === 'closed') {
        sharedAudioCtx = new AudioCtx();
      }
      const ctx = sharedAudioCtx;
      if (ctx.state === 'suspended') {
        void ctx.resume().catch(() => {});
      }
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(880, ctx.currentTime);
      osc.frequency.exponentialRampToValueAtTime(1320, ctx.currentTime + 0.12);
      gain.gain.setValueAtTime(0.08, ctx.currentTime);
      gain.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + 0.28);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start();
      osc.stop(ctx.currentTime + 0.3);
    } catch {}
  }

  async function toggleDesktopNotify(enable: boolean) {
    if (!enable) {
      desktopNotifyEnabled.value = false;
      return;
    }
    if (!('Notification' in window)) {
      ElMessage.warning('当前浏览器不支持系统桌面通知');
      desktopNotifyEnabled.value = false;
      return;
    }
    if (Notification.permission === 'granted') {
      desktopNotifyEnabled.value = true;
      return;
    }
    const perm = await Notification.requestPermission();
    desktopNotifyEnabled.value = perm === 'granted';
    if (perm !== 'granted') {
      ElMessage.warning('浏览器桌面通知权限未授予，已保留站内弹窗与声音提醒');
    }
  }

  function processIncomingAlerts(alerts: any[]) {
    liveAlerts.value = alerts;
    const matched = alerts.filter((a) => isAlertMatchedByConfig(a));
    if (!alertsBootstrapped) {
      alerts.forEach((a) => rememberAlertId(a.alertId));
      unreadAlertCount.value = Math.min(matched.length, 99);
      alertsBootstrapped = true;
      return;
    }
    const fresh: any[] = [];
    for (const a of alerts) {
      if (a?.alertId && !seenAlertIds.has(a.alertId)) {
        rememberAlertId(a.alertId);
        if (isAlertMatchedByConfig(a)) {
          fresh.push(a);
        }
      }
    }
    if (fresh.length > 0) {
      unreadAlertCount.value = Math.min(99, unreadAlertCount.value + fresh.length);
      playAlertChime();
      if (alertPopupEnabled.value || desktopNotifyEnabled.value) {
        fresh.slice(0, 3).forEach((sig) => {
          if (alertPopupEnabled.value) {
            ElNotification({
              title: sig.title || `${sig.symbol} 指标信号`,
              message: sig.message,
              type: sig.severity === 'HIGH' ? 'warning' : 'info',
              duration: 5000
            });
          }
          if (desktopNotifyEnabled.value && 'Notification' in window && Notification.permission === 'granted') {
            try {
              new Notification(sig.title, { body: sig.message });
            } catch {}
          }
        });
      }
    }
  }

  async function refreshAlertConfig() {
    if (!apiOnline.value) return;
    try {
      const res = await apiRequest('/alerts/config');
      indicatorEngineEnabled.value = res.indicatorEnabled !== false;
      alertConfig.value = res.alerts || null;
      alertPersistence.value = res.persistence || null;
      if (alertsBootstrapped && unreadAlertCount.value > activeLiveAlerts.value.length) {
        unreadAlertCount.value = Math.min(activeLiveAlerts.value.length, 99);
      }
    } catch {}
  }

  async function saveAlertConfig(nextAlerts: any) {
    const res = await apiRequest('/alerts/config', 'PUT', { alerts: nextAlerts });
    indicatorEngineEnabled.value = res.indicatorEnabled !== false;
    alertConfig.value = res.alerts || nextAlerts;
    if (res.persistence) alertPersistence.value = res.persistence;
    unreadAlertCount.value = Math.min(unreadAlertCount.value, activeLiveAlerts.value.length);
    return res;
  }

  async function refreshCustomAlerts() {
    if (!apiOnline.value) return;
    try {
      const res = await apiRequest('/alerts/custom');
      customAlertRules.value = Array.isArray(res?.rules) ? res.rules : [];
    } catch {}
  }

  async function ackAlerts(alertIds: string[], status: 'ACTIVE' | 'ACKNOWLEDGED' | 'DISMISSED', note?: string) {
    const res = await apiRequest('/alerts/ack', 'POST', { alertIds, status, note });
    if (res?.alertStates) {
      alertStates.value = res.alertStates;
    }
    return res;
  }

  function markAlertsRead() {
    unreadAlertCount.value = 0;
  }

  function refreshSystemStatus(): Promise<void> {
    if (systemStatusInFlight) return systemStatusInFlight;
    systemStatusInFlight = (async () => {
      for (let attempt = 0; attempt < 2; attempt++) {
        try {
          const next = await apiRequest('/system/status', 'GET', undefined, undefined, AbortSignal.timeout(5000));
          if (typeof next?.status !== 'string' || !next.status) throw new Error('无效的系统状态响应');
          sysStatus.value = next;
          systemStatusState.value = 'REACHABLE';
          systemStatusCheckedAt.value = Date.now();
          apiOnline.value = true;
          return;
        } catch (e) {
          const status = (e as { status?: number } | null)?.status;
          if (status === 401 || status === 403) {
            sysStatus.value = null;
            systemStatusCheckedAt.value = null;
            systemStatusState.value = 'UNAUTHORIZED';
            apiOnline.value = false;
            return;
          }
          if (attempt === 0) {
            await new Promise((r) => setTimeout(r, 350));
          } else {
            systemStatusState.value = 'UNREACHABLE';
            apiOnline.value = false;
          }
        }
      }
    })().finally(() => { systemStatusInFlight = undefined; });
    return systemStatusInFlight;
  }

  async function refreshActiveDataset(onlyIfChanged = false) {
    const request = ++liveDatasetRequest;
    try {
      const m = await fetchDataJson<any>('manifest.json');
      if (request !== liveDatasetRequest) return false;
      const publishedMs = m?.updatedAtUtcMs ?? m?.createdAtUtcMs;
      if (typeof m?.runId !== 'string' || !m.runId || !Array.isArray(m.symbols)
          || !Number.isFinite(publishedMs) || publishedMs <= 0 || publishedMs < lastLiveSyncUtcMs.value) {
        throw new Error('Invalid or older LIVE manifest');
      }
      const stamp = `${m.runId}_${publishedMs}_${m.generation ?? ""}`;
      if (onlyIfChanged && stamp === lastManifestStamp && !liveDatasetRefreshFailed.value) return false;

      const asset = <T = any>(file: string) => fetchDataJson<T>(dashboardAsset(m, file));
      const matrix = await asset('matrix_snapshots.json');
      if (request !== liveDatasetRequest) return false;
      if (matrix?.runId !== m.runId || !Array.isArray(matrix.frames)
          || !matrix.latestBySymbol || typeof matrix.latestBySymbol !== 'object' || Array.isArray(matrix.latestBySymbol)) {
        throw new Error('LIVE manifest and matrix are inconsistent');
      }

      latestDatasetCommit = request;
      manifest.value = m;
      matrixData.value = matrix;
      lastManifestStamp = stamp;
      lastLiveSyncUtcMs.value = publishedMs;
      liveDatasetRefreshFailed.value = false;
      metricsCache.value = {};
      indicatorRadar.value = null;
      alertQuality.value = null;
      crossAnalytics.value = null;
      allAiAssessments.value = {};

      const syms = activeSymbols.value;
      if (syms.length > 0) {
        if (!syms.includes(selectedChartSymbol.value)) selectedChartSymbol.value = syms[0];
        if (!syms.includes(selectedScoreSymbol.value)) selectedScoreSymbol.value = syms[0];
      }
      datasetVersion.value++;

      // Use API enrichments only when they match the committed batch. The fallback stays pinned.
      const panel = (file: string, api?: string) => {
        const pinned = () => asset(file).catch(() => null);
        if (!api || !apiOnline.value) return pinned();
        return apiRequest(api).then(doc => doc?.runId === m.runId ? doc : pinned(), pinned);
      };
      const [radarRes, alertRes, qualityRes, crossRes, aiEntries] = await Promise.all([
        panel('indicators_radar.json'),
        panel('alerts_live.json', '/alerts'),
        panel('alert_quality.json'),
        panel('cross_symbol_analytics.json', '/analytics/cross-symbol'),
        Promise.all(syms.map(async (sym) => {
          const rows = await asset<unknown>(`${sym}/ai_assessments.json`).catch(() => null);
          return [sym, Array.isArray(rows) ? rows : []] as const;
        }))
      ]);
      // An unchanged manifest poll is not a newer commit. Let these panels finish until a
      // successful newer publication supersedes this core snapshot.
      if (request === latestDatasetCommit) {
        indicatorRadar.value = radarRes?.runId === m.runId ? radarRes : null;
        alertQuality.value = qualityRes?.runId === m.runId ? qualityRes.report ?? null : null;
        crossAnalytics.value = crossRes?.runId === m.runId ? crossRes.analytics ?? null : null;
        if (alertRes?.runId === m.runId) {
          if (alertRes.alertStates && typeof alertRes.alertStates === 'object') alertStates.value = alertRes.alertStates;
          if (Array.isArray(alertRes.alerts)) processIncomingAlerts(alertRes.alerts);
        }
        allAiAssessments.value = Object.fromEntries(aiEntries);
      }
      return true;
    } catch {
      if (request === liveDatasetRequest) liveDatasetRefreshFailed.value = true;
      return false;
    }
  }

  async function checkLiveUpdatesSilently() {
    if (datasetPollPending) return;
    datasetPollPending = true;
    try {
      if (await refreshActiveDataset(true)) {
        await refreshSystemStatus();
        await refreshDataSources();
      }
    } finally {
      datasetPollPending = false;
    }
  }

  async function refreshDataSources() {
    if (!apiOnline.value) return;
    try {
      dataSourcesState.value = await apiRequest('/datasources');
    } catch {}
  }

  async function toggleAutoSwitch(enabled: boolean) {
    try {
      dataSourcesState.value = await apiRequest('/datasources/auto-switch', 'POST', { enabled });
      await refreshSystemStatus();
      ElMessage.success(enabled ? '已开启 K 线数据源自动故障切换' : '已关闭 K 线数据源自动故障切换');
    } catch (e: any) {
      ElMessage.error(`切换自动开关失败: ${e.message}`);
    }
  }

  async function switchDataSource(sourceId: string, triggerSync = true) {
    if (switchingDataSource.value) return;
    switchingDataSource.value = true;
    try {
      const syms = activeSymbols.value.length > 0 ? activeSymbols.value : ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY'];
      const res = await apiRequest('/datasources/switch', 'POST', {
        sourceId,
        triggerSync,
        symbols: syms,
        aiMode: manifest.value?.aiMode || 'mock'
      });
      if (res?.state) {
        dataSourcesState.value = res.state;
      } else {
        await refreshDataSources();
      }
      const datasetLoaded = !triggerSync || await refreshActiveDataset();
      await refreshSystemStatus();
      const name = res?.activeSourceName || sourceId;
      if (res?.syncWarning) {
        ElMessage.warning(`已切换活跃数据源为 ${name}，但即时拉取异常: ${res.syncWarning}`);
      } else if (!datasetLoaded && liveDatasetRefreshFailed.value) {
        ElMessage.warning(`已切换数据源至 ${name}，但看板未能读取新批次。`);
      } else if (triggerSync) {
        const calcMs = res?.syncResult?.refresh?.elapsedMs ?? 0;
        ElMessage.success(`已实时切换数据源至 ${name} 并完成全周期刷新 (${calcMs}ms)`);
      } else {
        ElMessage.success(`已实时切换活跃数据源至 ${name}`);
      }
      return res;
    } catch (e: any) {
      ElMessage.error(`切换数据源失败: ${e.message}`);
      throw e;
    } finally {
      switchingDataSource.value = false;
    }
  }

  async function runDataSourcesHealthCheck(allowAutoSwitch = false) {
    if (checkingDataSources.value) return;
    checkingDataSources.value = true;
    try {
      const res = await apiRequest('/datasources/health-check', 'POST', { allowAutoSwitch });
      if (res?.state) {
        dataSourcesState.value = res.state;
      } else {
        await refreshDataSources();
      }
      await refreshSystemStatus();
      if (res?.autoSwitched) {
        ElMessage.warning(
          `本次健康排查已切换至 ${res.switchOutcome?.activeSourceName || res.activeSourceId}`
        );
      } else {
        ElMessage.success(
          `健康排查完成：${res.healthyCount}/${res.checkedCount} 个启用源正常 (${res.elapsedMs}ms)`
        );
      }
      return res;
    } catch (e: any) {
      ElMessage.error(`健康排查失败: ${e.message}`);
      throw e;
    } finally {
      checkingDataSources.value = false;
    }
  }

  function setLivePollSec(sec: number) {
    livePollSec.value = sec;
    if (liveTimer !== null) {
      clearInterval(liveTimer);
      liveTimer = null;
    }
    if (sec > 0) {
      liveTimer = window.setInterval(() => {
        if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
        checkLiveUpdatesSilently();
      }, sec * 1000);
    }
  }

  async function syncFreeApiNow() {
    if (syncingLive.value) return;
    syncingLive.value = true;
    try {
      const syms = activeSymbols.value.length > 0 ? activeSymbols.value : ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY'];
      const res = await apiRequest('/live/sync', 'POST', {
        symbols: syms,
        totalMinutes: 720,
        warmupCacheSec: 600,
        aiMode: manifest.value?.aiMode || 'mock',
        threads: 4
      });
      const datasetLoaded = await refreshActiveDataset();
      await refreshSystemStatus();
      await refreshDataSources();
      if (!datasetLoaded && liveDatasetRefreshFailed.value) {
        ElMessage.warning('服务端已完成同步，但看板未能读取新批次，仍显示上次成功的数据。');
        return;
      }
      const syncMs = res?.sync?.elapsedMs ?? 0;
      const calcMs = res?.refresh?.elapsedMs ?? 0;
      const srcName = res?.sync?.sourceName || res?.sync?.provider || '活跃数据源';
      if (res?.sync?.failoverOccurred) {
        ElMessage.warning(
          `主源拉取异常，已自动故障切换至 ${srcName} 并完成同步 (${syms.length} 品种 · ${syncMs}ms + ${calcMs}ms)`
        );
      } else {
        ElMessage.success(`[${srcName}] 同步完成 (${syms.length} 品种 · 拉取 ${syncMs}ms + 全周期计算 ${calcMs}ms)`);
      }
    } catch (e: any) {
      ElMessage.error(`免费行情同步失败: ${e.message}`);
    } finally {
      syncingLive.value = false;
    }
  }

  async function refreshRunsAndTasks() {
    if (!apiOnline.value) return;
    try {
      const [runRes, taskRes] = await Promise.all([
        apiRequest('/runs'),
        apiRequest('/tasks')
      ]);
      runs.value = runRes.runs || [];
      tasks.value = taskRes.tasks || [];
    } catch {}
  }

  async function refreshInstruments() {
    if (!apiOnline.value) return;
    try {
      const res = await apiRequest('/instruments');
      instruments.value = res.instruments || [];
    } catch {}
  }

  let calendarRead = 0;
  async function refreshCalendarEvents() {
    if (!apiOnline.value) return;
    const request = ++calendarRead;
    try {
      const res = await apiRequest('/calendar/events');
      if (request !== calendarRead) return;
      calendarEvents.value = res.events || [];
      calendarMeta.value = {
        csvPath: res.csvPath,
        blackoutBeforeSec: res.blackoutBeforeSec,
        blackoutAfterSec: res.blackoutAfterSec,
        upcomingHighGoldCount: res.upcomingHighGoldCount,
        imminent24hGoldCount: res.imminent24hGoldCount
      };
    } catch {}
  }

  async function openReport(runId: string, target: string) {
    try {
      const res = await apiRequest(`/runs/${encodeURIComponent(runId)}/report/${encodeURIComponent(target)}`);
      reportTitle.value = target === 'summary'
        ? `多品种汇总评估报告 (${runId})`
        : `${target} 分周期评估报告 (${runId})`;
      reportMarkdown.value = res.markdown;
      reportDialogOpen.value = true;
    } catch (e: any) {
      ElMessage.error(`读取报告失败: ${e.message}`);
    }
  }

  async function getSymbolMetrics(symbol: string) {
    if (!metricsCache.value[symbol]) {
      const version = datasetVersion.value;
      const metrics = await fetchDataJson(dashboardAsset(manifest.value, `${symbol}/metrics_summary.json`));
      if (version !== datasetVersion.value) return null;
      metricsCache.value[symbol] = metrics;
    }
    return metricsCache.value[symbol];
  }

  async function refreshMt5Overview(accountId?: string, silent = true) {
    if (!apiOnline.value || mt5RefreshInFlight) return mt5Overview.value;
    if (accountId !== undefined) {
      mt5SelectedAccountId.value = accountId;
    }
    mt5RefreshInFlight = true;
    if (!silent) mt5Loading.value = true;
    try {
      const q = mt5SelectedAccountId.value
        ? `?accountId=${encodeURIComponent(mt5SelectedAccountId.value)}`
        : '';
      const res = await apiRequest(`/mt5/overview${q}`);
      mt5Overview.value = res;
      if (!mt5SelectedAccountId.value && res?.activeAccount?.accountId) {
        mt5SelectedAccountId.value = res.activeAccount.accountId;
      }
      return res;
    } catch {
      return mt5Overview.value;
    } finally {
      mt5RefreshInFlight = false;
      if (!silent) mt5Loading.value = false;
    }
  }

  async function setMt5StrategyMode(strategyId: string, desiredMode: string, reason?: string) {
    const res = await apiRequest(
      `/mt5/strategies/${encodeURIComponent(strategyId)}/mode`,
      'PUT',
      { desiredMode, reason: reason || '控制台切换策略开关' }
    );
    mt5Overview.value = res;
    return res;
  }

  async function updateMt5GlobalSettings(patch: Record<string, any>) {
    const res = await apiRequest('/mt5/global', 'PUT', patch);
    mt5Overview.value = res;
    return res;
  }

  async function saveMt5Strategy(strategy: Record<string, any>, editingId?: string) {
    const res = editingId
      ? await apiRequest(`/mt5/strategies/${encodeURIComponent(editingId)}`, 'PUT', strategy)
      : await apiRequest('/mt5/strategies', 'POST', strategy);
    mt5Overview.value = res;
    return res;
  }

  async function deleteMt5Strategy(strategyId: string) {
    const res = await apiRequest(`/mt5/strategies/${encodeURIComponent(strategyId)}`, 'DELETE');
    mt5Overview.value = res;
    return res;
  }

  async function toggleMt5Mock(enabled: boolean) {
    const res = await apiRequest('/mt5/mock', 'POST', { enabled });
    mt5Overview.value = res;
    if (!enabled) {
      mt5SelectedAccountId.value = res?.activeAccount?.accountId || '';
    }
    return res;
  }

  function connectSseStream() {
    if (!apiOnline.value || typeof EventSource === 'undefined') return;
    if (sseSource) {
      try { sseSource.close(); } catch {}
      sseSource = null;
    }
    try {
      const es = new EventSource('/api/stream/events');
      sseSource = es;

      es.addEventListener('CONNECTED', () => {
        sseConnected.value = true;
      });
      es.addEventListener('LIVE_REFRESH', async () => {
        await refreshActiveDataset();
        await refreshSystemStatus();
      });
      es.addEventListener('TASK_UPDATE', async (ev: MessageEvent) => {
        try {
          const parsed = JSON.parse(ev.data || '{}');
          const st = parsed?.payload?.status;
          if (st === 'COMPLETED') {
            ElMessage.success('后台回测已完成，结果已归档，当前看板不变');
          } else if (st === 'FAILED') {
            ElMessage.error(`SSE 推送：回测任务失败 (${parsed?.payload?.error || ''})`);
          }
        } catch {}
        await refreshRunsAndTasks();
        await refreshSystemStatus();
      });
      es.addEventListener('DATA_SOURCE_FAILOVER', async (ev: MessageEvent) => {
        try {
          const parsed = JSON.parse(ev.data || '{}');
          const p = parsed?.payload || {};
          ElNotification({
            title: `数据源切换 (${p.domain || 'KLINE'})`,
            message: `${p.from || ''} → ${p.to || ''} (${p.reason || p.mode || ''})`,
            type: 'warning',
            duration: 6000
          });
        } catch {}
        await refreshDataSources();
        await refreshSystemStatus();
      });
      es.addEventListener('CONFIG_CHANGED', async (ev: MessageEvent) => {
        try {
          const parsed = JSON.parse(ev.data || '{}');
          const configKey = parsed?.payload?.configKey;
          if (!configKey || configKey === 'ui_preferences') {
            void useFavoriteMenuStore().loadFromServer();
            void useChartIndicatorPrefStore().loadFromServer();
          }
        } catch {}
        await refreshSystemStatus();
        await refreshAlertConfig();
      });
      es.addEventListener('MT5_PNL_UPDATE', async () => {
        await refreshMt5Overview(undefined, true);
      });
      es.addEventListener('MT5_SWITCH_SYNCED', async () => {
        await refreshMt5Overview(undefined, true);
      });
      es.addEventListener('MT5_ALERT', async (ev: MessageEvent) => {
        try {
          const parsed = JSON.parse(ev.data || '{}');
          const p = parsed?.payload || {};
          ElNotification({
            title: p.kind === 'DAILY_LOSS_GUARD' ? 'MT5 日亏风控保护触发' : 'MT5 终端状态预警',
            message: p.message || 'MT5 状态变更',
            type: 'warning',
            duration: 7000
          });
        } catch {}
        await refreshMt5Overview(undefined, true);
      });
      es.addEventListener('MT5_BT_STATUS', async () => {
        mt5BtVersion.value++;
        await refreshMt5BtBadge();
      });
      es.addEventListener('MT5_BT_ARCHIVED', async (ev: MessageEvent) => {
        mt5BtVersion.value++;
        await refreshMt5BtBadge();
        try {
          const parsed = JSON.parse(ev.data || '{}');
          const p = parsed?.payload || {};
          if (p.archiveMode === 'AUTO') {
            ElNotification({
              title: 'MT5 回测已自动存档',
              message: `${p.name || p.archiveId} (${p.status === 'STAGING' ? '草稿区' : '正式存档'})`,
              type: 'success',
              duration: 5000
            });
          }
        } catch {}
      });
      es.addEventListener('MT5_BT_AI_DONE', async () => {
        mt5BtVersion.value++;
      });
      es.onerror = () => {
        sseConnected.value = false;
      };
    } catch {
      sseConnected.value = false;
    }
  }

  async function refreshMt5BtBadge() {
    if (!apiOnline.value) return;
    try {
      const ov = await apiRequest('/mt5/backtest/overview');
      mt5BtRunningCount.value = Number(ov?.runningJobCount || 0);
    } catch {}
  }

  let visibilityListenerBound = false;

  async function pollTasksOnce() {
    if (!apiOnline.value) return;
    try {
      const res = await apiRequest('/tasks');
      tasks.value = res.tasks || [];
      const isRunning = runningTaskCount.value > 0;
      if (hadRunningTasks && !isRunning) {
        ElMessage.success('后台回测任务已结束，请在任务页查看结果。');
        await refreshActiveDataset();
        await refreshRunsAndTasks();
        await refreshSystemStatus();
      }
      hadRunningTasks = isRunning;
    } catch {}
  }

  function onDocumentVisibilityChange() {
    if (typeof document === 'undefined' || document.visibilityState !== 'visible') return;
    if (apiOnline.value) {
      void pollTasksOnce();
      void checkLiveUpdatesSilently();
    }
  }

  async function bootstrap() {
    await refreshSystemStatus();
    await refreshAlertConfig();
    await Promise.all([
      refreshActiveDataset(),
      refreshRunsAndTasks(),
      refreshInstruments(),
      refreshCalendarEvents(),
      refreshDataSources(),
      refreshMt5Overview(undefined, true),
      refreshMt5BtBadge()
    ]);

    connectSseStream();
    setLivePollSec(livePollSec.value);

    if (typeof document !== 'undefined' && !visibilityListenerBound) {
      document.addEventListener('visibilitychange', onDocumentVisibilityChange);
      visibilityListenerBound = true;
    }

    if (pollTimer === null) {
      pollTimer = window.setInterval(async () => {
        if (!apiOnline.value) return;
        if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
        // Skip idle polling while SSE is healthy and no tasks are in flight
        if (sseConnected.value && !hadRunningTasks && runningTaskCount.value === 0) return;
        await pollTasksOnce();
      }, 3000);
    }
  }

  function markTasksSubmitted() {
    hadRunningTasks = true;
  }

  function dispose() {
    if (typeof document !== 'undefined' && visibilityListenerBound) {
      document.removeEventListener('visibilitychange', onDocumentVisibilityChange);
      visibilityListenerBound = false;
    }
    if (pollTimer !== null) {
      window.clearInterval(pollTimer);
      pollTimer = null;
    }
    if (liveTimer !== null) {
      window.clearInterval(liveTimer);
      liveTimer = null;
    }
    if (sseSource) {
      try { sseSource.close(); } catch {}
      sseSource = null;
      sseConnected.value = false;
    }
    if (sharedAudioCtx && sharedAudioCtx.state !== 'closed') {
      void sharedAudioCtx.close().catch(() => {});
      sharedAudioCtx = null;
    }
  }

  async function refreshMacroContext(force = false) {
    if (macroLoading.value || (!force && macroContext.value && Date.now() - macroFetchedAtMs < 60_000)) {
      return macroContext.value;
    }
    macroLoading.value = true;
    try {
      macroContext.value = await apiRequest(force ? '/macro/refresh' : '/macro/context', force ? 'POST' : 'GET');
      macroFetchedAtMs = Date.now();
      macroRefreshFailed.value = false;
    } catch {
      macroRefreshFailed.value = true;
    } finally {
      macroLoading.value = false;
    }
    return macroContext.value;
  }

  async function refreshLatestBriefing() {
    try {
      const res = await apiRequest('/briefings');
      const list = Array.isArray(res?.briefings) ? res.briefings : [];
      latestBriefing.value = list[0] || null;
    } catch {
      // Non-blocking
    }
  }

  return {
    apiOnline,
    sysStatus,
    systemStatusState,
    systemStatusCheckedAt,
    manifest,
    matrixData,
    indicatorRadar,
    liveAlerts,
    alertStates,
    alertQuality,
    crossAnalytics,
    customAlertRules,
    activeLiveAlerts,
    alertConfig,
    alertPersistence,
    indicatorEngineEnabled,
    runs,
    tasks,
    instruments,
    calendarEvents,
    calendarMeta,
    imminent24hGoldCount,
    upcomingGoldEvents,
    nextMajorGoldEvent,
    allAiAssessments,
    activeSymbols,
    totalAiCount,
    runningTaskCount,
    datasetVersion,
    livePollSec,
    syncingLive,
    lastLiveSyncUtcMs,
    liveDatasetRefreshFailed,
    sseConnected,
    dataSourcesState,
    switchingDataSource,
    checkingDataSources,
    mt5Overview,
    mt5SelectedAccountId,
    mt5Loading,
    mt5ActiveAccount,
    mt5Online,
    mt5OpenPositionsCount,
    mt5FloatingPnl,
    mt5BtRunningCount,
    mt5BtVersion,
    macroContext,
    macroLoading,
    macroRefreshFailed,
    latestBriefing,
    refreshMacroContext,
    refreshLatestBriefing,
    refreshMt5BtBadge,
    alertDrawerOpen,
    unreadAlertCount,
    alertPopupEnabled,
    alertSoundEnabled,
    desktopNotifyEnabled,
    selectedChartSymbol,
    selectedChartTf,
    selectedScoreSymbol,
    selectedScoreTf,
    aiDrawerOpen,
    newTaskDialogOpen,
    reportDialogOpen,
    reportTitle,
    reportMarkdown,
    bootstrap,
    refreshSystemStatus,
    refreshActiveDataset,
    refreshAlertConfig,
    saveAlertConfig,
    refreshCustomAlerts,
    ackAlerts,
    isSymbolAlertEnabled,
    isAlertMatchedByConfig,
    refreshRunsAndTasks,
    refreshInstruments,
    refreshCalendarEvents,
    setLivePollSec,
    syncFreeApiNow,
    refreshDataSources,
    toggleAutoSwitch,
    switchDataSource,
    runDataSourcesHealthCheck,
    refreshMt5Overview,
    setMt5StrategyMode,
    updateMt5GlobalSettings,
    saveMt5Strategy,
    deleteMt5Strategy,
    toggleMt5Mock,
    toggleDesktopNotify,
    markAlertsRead,
    playAlertChime,
    openReport,
    getSymbolMetrics,
    markTasksSubmitted,
    dispose
  };
});
