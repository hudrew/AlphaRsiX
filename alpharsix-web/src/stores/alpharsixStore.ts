import { defineStore } from 'pinia';
import { ref, computed } from 'vue';
import { ElMessage, ElNotification } from 'element-plus';
import { apiRequest, fetchDataJson } from '@/api/client';
import { dashboardAsset } from '@/utils/dashboardPublication';
import { useChartIndicatorPrefStore } from '@/stores/chartIndicatorPrefStore';
import { useFavoriteMenuStore } from '@/stores/favoriteMenuStore';
import { createAlertModule } from '@/stores/modules/useAlertModule';
import { createMt5Module } from '@/stores/modules/useMt5Module';
import { createMacroCalendarModule } from '@/stores/modules/useMacroCalendarModule';
import { getErrorMessage, reportClientIssue } from '@/utils/diagnostics';
import type {
  AlertStatus,
  BacktestTask,
  CrossSymbolAnalytics,
  DashboardManifest,
  DataSourcesState,
  IndicatorRadarData,
  InstrumentSpec,
  LiveAlert,
  MatrixData,
  RunSummary,
  SystemStatus,
  SystemStatusState
} from '@/types/alpharsix';

export const useAlpharsixStore = defineStore('alpharsix', () => {
  const apiOnline = ref(false);
  const sysStatus = ref<SystemStatus | null>(null);
  const systemStatusState = ref<SystemStatusState>('UNCHECKED');
  const systemStatusCheckedAt = ref<number | null>(null);
  let systemStatusInFlight: Promise<void> | undefined;

  const manifest = ref<DashboardManifest | null>(null);
  const matrixData = ref<MatrixData | null>(null);
  const indicatorRadar = ref<IndicatorRadarData | null>(null);
  const crossAnalytics = ref<CrossSymbolAnalytics | null>(null);

  const runs = ref<RunSummary[]>([]);
  const tasks = ref<BacktestTask[]>([]);
  const instruments = ref<InstrumentSpec[]>([]);
  const allAiAssessments = ref<Record<string, Array<Record<string, unknown>>>>({});
  const metricsCache = ref<Record<string, Record<string, unknown>>>({});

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
  const dataSourcesState = ref<DataSourcesState | null>(null);
  const switchingDataSource = ref(false);
  const checkingDataSources = ref(false);

  // Domain sub-modules
  const alertModule = createAlertModule(apiOnline);
  const mt5Module = createMt5Module(apiOnline);
  const macroCalendarModule = createMacroCalendarModule(apiOnline);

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
  let hadRunningTasks = false;
  let lastManifestStamp = '';

  const activeSymbols = computed<string[]>(() =>
    (manifest.value?.symbols || []).map((s) => s.symbol)
  );

  const totalAiCount = computed(() =>
    Object.values(allAiAssessments.value).reduce((acc, list) => acc + list.length, 0)
  );

  const runningTaskCount = computed(() =>
    tasks.value.filter((t) => t.status === 'RUNNING' || t.status === 'QUEUED').length
  );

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
      const m = await fetchDataJson<DashboardManifest>('manifest.json');
      if (request !== liveDatasetRequest) return false;
      const publishedMs = m?.updatedAtUtcMs ?? m?.createdAtUtcMs;
      if (typeof m?.runId !== 'string' || !m.runId || !Array.isArray(m.symbols)
          || !Number.isFinite(publishedMs) || publishedMs <= 0 || publishedMs < lastLiveSyncUtcMs.value) {
        throw new Error('Invalid or older LIVE manifest');
      }
      const stamp = `${m.runId}_${publishedMs}_${m.generation ?? ''}`;
      if (onlyIfChanged && stamp === lastManifestStamp && !liveDatasetRefreshFailed.value) return false;

      const asset = <T = Record<string, unknown>>(file: string) => fetchDataJson<T>(dashboardAsset(m, file));
      const matrix = await asset<MatrixData>('matrix_snapshots.json');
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
      alertModule.alertQuality.value = null;
      crossAnalytics.value = null;
      allAiAssessments.value = {};

      const syms = activeSymbols.value;
      if (syms.length > 0) {
        if (!syms.includes(selectedChartSymbol.value)) selectedChartSymbol.value = syms[0];
        if (!syms.includes(selectedScoreSymbol.value)) selectedScoreSymbol.value = syms[0];
      }
      datasetVersion.value++;

      // Use API enrichments only when they match the committed batch. The fallback stays pinned.
      const panel = <T extends { runId?: string }>(file: string, api?: string): Promise<T | null> => {
        const pinned = () => asset<T>(file).catch(() => null);
        if (!api || !apiOnline.value) return pinned();
        return apiRequest<T>(api).then((doc) => (doc?.runId === m.runId ? doc : pinned()), pinned);
      };
      const [radarRes, alertRes, qualityRes, crossRes, aiEntries] = await Promise.all([
        panel<IndicatorRadarData>('indicators_radar.json'),
        panel<{ runId?: string; alertStates?: Record<string, AlertStatus>; alerts?: LiveAlert[] }>('alerts_live.json', '/alerts'),
        panel<{ runId?: string; report?: Record<string, unknown> | null }>('alert_quality.json'),
        panel<{ runId?: string; analytics?: CrossSymbolAnalytics | null }>('cross_symbol_analytics.json', '/analytics/cross-symbol'),
        Promise.all(syms.map(async (sym) => {
          const rows = await asset<unknown>(`${sym}/ai_assessments.json`).catch(() => null);
          return [sym, Array.isArray(rows) ? (rows as Array<Record<string, unknown>>) : []] as const;
        }))
      ]);
      // An unchanged manifest poll is not a newer commit. Let these panels finish until a
      // successful newer publication supersedes this core snapshot.
      if (request === latestDatasetCommit) {
        indicatorRadar.value = radarRes?.runId === m.runId ? radarRes : null;
        alertModule.alertQuality.value = qualityRes?.runId === m.runId ? qualityRes.report ?? null : null;
        crossAnalytics.value = crossRes?.runId === m.runId ? crossRes.analytics ?? null : null;
        if (alertRes?.runId === m.runId) {
          if (alertRes.alertStates && typeof alertRes.alertStates === 'object') {
            alertModule.alertStates.value = alertRes.alertStates;
          }
          if (Array.isArray(alertRes.alerts)) {
            alertModule.processIncomingAlerts(alertRes.alerts);
          }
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
    } catch (err: unknown) {
      reportClientIssue('alpharsixStore:refreshDataSources', err);
    }
  }

  async function toggleAutoSwitch(enabled: boolean) {
    try {
      dataSourcesState.value = await apiRequest('/datasources/auto-switch', 'POST', { enabled });
      await refreshSystemStatus();
      ElMessage.success(enabled ? '已开启 K 线数据源自动故障切换' : '已关闭 K 线数据源自动故障切换');
    } catch (e: unknown) {
      ElMessage.error(`切换自动开关失败: ${getErrorMessage(e)}`);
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
    } catch (e: unknown) {
      ElMessage.error(`切换数据源失败: ${getErrorMessage(e)}`);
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
    } catch (e: unknown) {
      ElMessage.error(`健康排查失败: ${getErrorMessage(e)}`);
      throw e;
    } finally {
      checkingDataSources.value = false;
    }
  }

  let ssePollTick = 0;

  function setLivePollSec(sec: number) {
    livePollSec.value = sec;
    ssePollTick = 0;
    if (liveTimer !== null) {
      clearInterval(liveTimer);
      liveTimer = null;
    }
    if (sec > 0) {
      liveTimer = window.setInterval(() => {
        if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
        // Throttle redundant manifest polls while SSE is healthy (4x interval heartbeat).
        if (sseConnected.value && !liveDatasetRefreshFailed.value) {
          ssePollTick = (ssePollTick + 1) % 4;
          if (ssePollTick !== 0) return;
        } else {
          ssePollTick = 0;
        }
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
    } catch (e: unknown) {
      ElMessage.error(`免费行情同步失败: ${getErrorMessage(e)}`);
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
    } catch (err: unknown) {
      reportClientIssue('alpharsixStore:refreshRunsAndTasks', err);
    }
  }

  async function refreshInstruments() {
    if (!apiOnline.value) return;
    try {
      const res = await apiRequest('/instruments');
      instruments.value = res.instruments || [];
    } catch (err: unknown) {
      reportClientIssue('alpharsixStore:refreshInstruments', err);
    }
  }

  async function openReport(runId: string, target: string) {
    try {
      const res = await apiRequest(`/runs/${encodeURIComponent(runId)}/report/${encodeURIComponent(target)}`);
      reportTitle.value = target === 'summary'
        ? `多品种汇总评估报告 (${runId})`
        : `${target} 分周期评估报告 (${runId})`;
      reportMarkdown.value = res.markdown;
      reportDialogOpen.value = true;
    } catch (e: unknown) {
      ElMessage.error(`读取报告失败: ${getErrorMessage(e)}`);
    }
  }

  async function getSymbolMetrics(symbol: string) {
    if (!metricsCache.value[symbol]) {
      const version = datasetVersion.value;
      const metrics = await fetchDataJson<Record<string, unknown>>(dashboardAsset(manifest.value, `${symbol}/metrics_summary.json`));
      if (version !== datasetVersion.value) return null;
      metricsCache.value[symbol] = metrics;
    }
    return metricsCache.value[symbol];
  }

  function parseSsePayload(eventName: string, raw: string | undefined): Record<string, unknown> {
    try {
      const parsed = JSON.parse(raw || '{}');
      return parsed && typeof parsed === 'object' ? (parsed as Record<string, unknown>) : {};
    } catch (err: unknown) {
      reportClientIssue(`alpharsixStore:sse:${eventName}`, err);
      return {};
    }
  }

  function connectSseStream() {
    if (!apiOnline.value || typeof EventSource === 'undefined') return;
    if (sseSource) {
      try {
        sseSource.close();
      } catch (err: unknown) {
        reportClientIssue('alpharsixStore:sseClose', err);
      }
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
        const parsed = parseSsePayload('TASK_UPDATE', ev.data);
        const payload = (parsed.payload as Record<string, unknown> | undefined) ?? {};
        const st = payload.status;
        if (st === 'COMPLETED') {
          ElMessage.success('后台回测已完成，结果已归档，当前看板不变');
        } else if (st === 'FAILED') {
          ElMessage.error(`SSE 推送：回测任务失败 (${String(payload.error || '')})`);
        }
        await refreshRunsAndTasks();
        await refreshSystemStatus();
      });
      es.addEventListener('DATA_SOURCE_FAILOVER', async (ev: MessageEvent) => {
        const parsed = parseSsePayload('DATA_SOURCE_FAILOVER', ev.data);
        const p = (parsed.payload as Record<string, unknown> | undefined) ?? {};
        if (Object.keys(p).length > 0) {
          ElNotification({
            title: `数据源切换 (${String(p.domain || 'KLINE')})`,
            message: `${String(p.from || '')} → ${String(p.to || '')} (${String(p.reason || p.mode || '')})`,
            type: 'warning',
            duration: 6000
          });
        }
        await refreshDataSources();
        await refreshSystemStatus();
      });
      es.addEventListener('CONFIG_CHANGED', async (ev: MessageEvent) => {
        const parsed = parseSsePayload('CONFIG_CHANGED', ev.data);
        const payload = (parsed.payload as Record<string, unknown> | undefined) ?? {};
        const configKey = payload.configKey;
        if (!configKey || configKey === 'ui_preferences') {
          void useFavoriteMenuStore().loadFromServer();
          void useChartIndicatorPrefStore().loadFromServer();
        }
        await refreshSystemStatus();
        await alertModule.refreshAlertConfig();
      });
      es.addEventListener('MT5_PNL_UPDATE', async () => {
        await mt5Module.refreshMt5Overview(undefined, true);
      });
      es.addEventListener('MT5_SWITCH_SYNCED', async () => {
        await mt5Module.refreshMt5Overview(undefined, true);
      });
      es.addEventListener('MT5_ALERT', async (ev: MessageEvent) => {
        const parsed = parseSsePayload('MT5_ALERT', ev.data);
        const p = (parsed.payload as Record<string, unknown> | undefined) ?? {};
        if (Object.keys(p).length > 0) {
          ElNotification({
            title: p.kind === 'DAILY_LOSS_GUARD' ? 'MT5 日亏风控保护触发' : 'MT5 终端状态预警',
            message: String(p.message || 'MT5 状态变更'),
            type: 'warning',
            duration: 7000
          });
        }
        await mt5Module.refreshMt5Overview(undefined, true);
      });
      es.addEventListener('MT5_BT_STATUS', async () => {
        mt5Module.mt5BtVersion.value++;
        await mt5Module.refreshMt5BtBadge();
      });
      es.addEventListener('MT5_BT_ARCHIVED', async (ev: MessageEvent) => {
        mt5Module.mt5BtVersion.value++;
        await mt5Module.refreshMt5BtBadge();
        const parsed = parseSsePayload('MT5_BT_ARCHIVED', ev.data);
        const p = (parsed.payload as Record<string, unknown> | undefined) ?? {};
        if (p.archiveMode === 'AUTO') {
          ElNotification({
            title: 'MT5 回测已自动存档',
            message: `${String(p.name || p.archiveId || '')} (${p.status === 'STAGING' ? '草稿区' : '正式存档'})`,
            type: 'success',
            duration: 5000
          });
        }
      });
      es.addEventListener('MT5_BT_AI_DONE', async () => {
        mt5Module.mt5BtVersion.value++;
      });
      es.onerror = () => {
        sseConnected.value = false;
      };
    } catch (err: unknown) {
      reportClientIssue('alpharsixStore:connectSseStream', err);
      sseConnected.value = false;
    }
  }

  let visibilityListenerBound = false;
  let tasksPollInFlight = false;

  async function pollTasksOnce() {
    if (!apiOnline.value || tasksPollInFlight) return;
    tasksPollInFlight = true;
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
    } catch (err: unknown) {
      reportClientIssue('alpharsixStore:pollTasksOnce', err);
    } finally {
      tasksPollInFlight = false;
    }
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
    await Promise.all([
      alertModule.refreshAlertConfig().then(() => refreshActiveDataset()),
      refreshRunsAndTasks(),
      refreshInstruments(),
      macroCalendarModule.refreshCalendarEvents(),
      refreshDataSources(),
      mt5Module.refreshMt5Overview(undefined, true),
      mt5Module.refreshMt5BtBadge()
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
      try {
        sseSource.close();
      } catch (err: unknown) {
        reportClientIssue('alpharsixStore:disposeSse', err);
      }
      sseSource = null;
      sseConnected.value = false;
    }
    alertModule.disposeAlertAudio();
  }

  return {
    apiOnline,
    sysStatus,
    systemStatusState,
    systemStatusCheckedAt,
    manifest,
    matrixData,
    indicatorRadar,
    crossAnalytics,
    runs,
    tasks,
    instruments,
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
    selectedChartSymbol,
    selectedChartTf,
    selectedScoreSymbol,
    selectedScoreTf,
    aiDrawerOpen,
    newTaskDialogOpen,
    reportDialogOpen,
    reportTitle,
    reportMarkdown,
    // Alert domain module
    liveAlerts: alertModule.liveAlerts,
    alertStates: alertModule.alertStates,
    alertQuality: alertModule.alertQuality,
    customAlertRules: alertModule.customAlertRules,
    activeLiveAlerts: alertModule.activeLiveAlerts,
    alertConfig: alertModule.alertConfig,
    alertPersistence: alertModule.alertPersistence,
    indicatorEngineEnabled: alertModule.indicatorEngineEnabled,
    alertDrawerOpen: alertModule.alertDrawerOpen,
    unreadAlertCount: alertModule.unreadAlertCount,
    alertPopupEnabled: alertModule.alertPopupEnabled,
    alertSoundEnabled: alertModule.alertSoundEnabled,
    desktopNotifyEnabled: alertModule.desktopNotifyEnabled,
    refreshAlertConfig: alertModule.refreshAlertConfig,
    saveAlertConfig: alertModule.saveAlertConfig,
    refreshCustomAlerts: alertModule.refreshCustomAlerts,
    ackAlerts: alertModule.ackAlerts,
    isSymbolAlertEnabled: alertModule.isSymbolAlertEnabled,
    isAlertMatchedByConfig: alertModule.isAlertMatchedByConfig,
    toggleDesktopNotify: alertModule.toggleDesktopNotify,
    markAlertsRead: alertModule.markAlertsRead,
    playAlertChime: alertModule.playAlertChime,
    // MT5 domain module
    mt5Overview: mt5Module.mt5Overview,
    mt5SelectedAccountId: mt5Module.mt5SelectedAccountId,
    mt5Loading: mt5Module.mt5Loading,
    mt5ActiveAccount: mt5Module.mt5ActiveAccount,
    mt5Online: mt5Module.mt5Online,
    mt5OpenPositionsCount: mt5Module.mt5OpenPositionsCount,
    mt5FloatingPnl: mt5Module.mt5FloatingPnl,
    mt5BtRunningCount: mt5Module.mt5BtRunningCount,
    mt5BtVersion: mt5Module.mt5BtVersion,
    refreshMt5Overview: mt5Module.refreshMt5Overview,
    setMt5StrategyMode: mt5Module.setMt5StrategyMode,
    updateMt5GlobalSettings: mt5Module.updateMt5GlobalSettings,
    saveMt5Strategy: mt5Module.saveMt5Strategy,
    deleteMt5Strategy: mt5Module.deleteMt5Strategy,
    toggleMt5Mock: mt5Module.toggleMt5Mock,
    refreshMt5BtBadge: mt5Module.refreshMt5BtBadge,
    // Macro & Calendar domain module
    calendarEvents: macroCalendarModule.calendarEvents,
    calendarMeta: macroCalendarModule.calendarMeta,
    imminent24hGoldCount: macroCalendarModule.imminent24hGoldCount,
    upcomingGoldEvents: macroCalendarModule.upcomingGoldEvents,
    nextMajorGoldEvent: macroCalendarModule.nextMajorGoldEvent,
    macroContext: macroCalendarModule.macroContext,
    macroLoading: macroCalendarModule.macroLoading,
    macroRefreshFailed: macroCalendarModule.macroRefreshFailed,
    latestBriefing: macroCalendarModule.latestBriefing,
    refreshCalendarEvents: macroCalendarModule.refreshCalendarEvents,
    refreshMacroContext: macroCalendarModule.refreshMacroContext,
    refreshLatestBriefing: macroCalendarModule.refreshLatestBriefing,
    // Core control plane actions
    bootstrap,
    refreshSystemStatus,
    refreshActiveDataset,
    refreshRunsAndTasks,
    refreshInstruments,
    setLivePollSec,
    syncFreeApiNow,
    refreshDataSources,
    toggleAutoSwitch,
    switchDataSource,
    runDataSourcesHealthCheck,
    openReport,
    getSymbolMetrics,
    markTasksSubmitted,
    dispose
  };
});
