import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';

const { mockElNotification, mockElMessage, mockApiRequest, mockFetchDataJson } = vi.hoisted(() => ({
  mockElNotification: vi.fn(),
  mockElMessage: {
    success: vi.fn(),
    warning: vi.fn(),
    error: vi.fn()
  },
  mockApiRequest: vi.fn(),
  mockFetchDataJson: vi.fn()
}));

vi.mock('element-plus', () => ({
  ElNotification: mockElNotification,
  ElMessage: mockElMessage
}));

vi.mock('@/api/client', () => ({
  apiRequest: mockApiRequest,
  fetchDataJson: mockFetchDataJson
}));

import { useAlpharsixStore } from '@/stores/alpharsixStore';

describe('stores/alpharsixStore', () => {
  beforeEach(() => {
    window.localStorage.clear();
    vi.clearAllMocks();
    setActivePinia(createPinia());
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('marks a retained system snapshot offline, coalesces requests, and clears stale data on authorization failure', async () => {
    vi.useFakeTimers();
    const store = useAlpharsixStore();
    const sample = { status: 'UP', activeRunId: 'initial' };
    mockApiRequest.mockResolvedValueOnce(sample);
    await store.refreshSystemStatus();
    expect(store.systemStatusState).toBe('REACHABLE');
    const successAt = store.systemStatusCheckedAt;
    mockApiRequest.mockRejectedValueOnce(new Error('offline')).mockRejectedValueOnce(new Error('offline'));
    const pending = store.refreshSystemStatus();
    const same = store.refreshSystemStatus();
    await vi.advanceTimersByTimeAsync(350);
    await Promise.all([pending, same]);
    expect(mockApiRequest).toHaveBeenCalledTimes(3);
    expect(store.systemStatusState).toBe('UNREACHABLE');
    expect(store.systemStatusCheckedAt).toBe(successAt);
    expect(store.sysStatus).toEqual(sample);
    mockApiRequest.mockRejectedValueOnce(Object.assign(new Error('forbidden'), { status: 403 }));
    await store.refreshSystemStatus();
    expect(store.systemStatusState).toBe('UNAUTHORIZED');
    expect(store.sysStatus).toBeNull();
    expect(store.systemStatusCheckedAt).toBeNull();
    mockApiRequest.mockResolvedValueOnce({ status: 'UP', activeRunId: 'recovered' });
    await store.refreshSystemStatus();
    expect(store.systemStatusState).toBe('REACHABLE');
    expect(store.sysStatus.activeRunId).toBe('recovered');
  });

  it('filters alerts by monitored symbols, timeframes, severity and custom alert bypass', () => {
    const store = useAlpharsixStore();
    store.alertConfig = {
      enabled: true,
      monitoredSymbols: ['XAUUSD', 'EURUSD'],
      monitoredTimeframes: ['M15', 'H1'],
      minSeverity: 'MEDIUM'
    };

    expect(store.isSymbolAlertEnabled('xauusd')).toBe(true);
    expect(store.isSymbolAlertEnabled('USDJPY')).toBe(false);

    store.liveAlerts = [
      { alertId: 'a1', symbol: 'XAUUSD', timeframe: 'M15', severity: 'HIGH', category: 'ALPHARSIX' },
      { alertId: 'a2', symbol: 'XAUUSD', timeframe: 'M15', severity: 'INFO', category: 'ALPHARSIX' },
      { alertId: 'a3', symbol: 'USDJPY', timeframe: 'M15', severity: 'HIGH', category: 'ALPHARSIX' },
      { alertId: 'a4', symbol: 'XAUUSD', timeframe: 'M5', severity: 'HIGH', category: 'ALPHARSIX' },
      { alertId: 'a5', symbol: 'GBPJPY', timeframe: 'D1', severity: 'INFO', category: 'CUSTOM_ALERT' }
    ];

    expect(store.activeLiveAlerts.map((a) => a.alertId)).toEqual(['a1', 'a5']);

    store.alertConfig = { enabled: false };
    expect(store.isSymbolAlertEnabled('XAUUSD')).toBe(false);
    expect(store.activeLiveAlerts.map((a) => a.alertId)).toEqual(['a5']);
  });

  it('bootstraps unread alerts silently, then deduplicates and notifies only on genuinely new alerts', async () => {
    const store = useAlpharsixStore();
    store.apiOnline = false;
    store.alertSoundEnabled = false;
    store.alertPopupEnabled = true;

    const firstBatch = [
      { alertId: 'a1', symbol: 'XAUUSD', timeframe: 'H1', severity: 'HIGH', title: '突破阻力', message: 'msg1' }
    ];
    const secondBatch = [
      ...firstBatch,
      { alertId: 'a2', symbol: 'XAUUSD', timeframe: 'H1', severity: 'HIGH', title: '扫损反转', message: 'msg2' }
    ];

    let call = 0;
    mockFetchDataJson.mockImplementation(async (path: string) => {
      if (path === 'manifest.json') {
        return { runId: 'run-1', updatedAtUtcMs: 1700000000000, symbols: [{ symbol: 'XAUUSD' }] };
      }
      if (path === 'matrix_snapshots.json') return { runId: 'run-1', frames: [], latestBySymbol: {} };
      if (path === 'alerts_live.json') return { runId: 'run-1', alerts: call === 0 ? firstBatch : secondBatch, alertStates: {} };
      if (path === 'XAUUSD/ai_assessments.json') return [{ id: 'ai-1' }];
      return null;
    });

    await store.refreshActiveDataset();
    expect(store.unreadAlertCount).toBe(1);
    expect(mockElNotification).not.toHaveBeenCalled();
    expect(store.totalAiCount).toBe(1);
    expect(store.datasetVersion).toBe(1);

    store.markAlertsRead();
    expect(store.unreadAlertCount).toBe(0);

    call = 1;
    await store.refreshActiveDataset();
    expect(store.unreadAlertCount).toBe(1);
    expect(mockElNotification).toHaveBeenCalledTimes(1);
    expect(mockElNotification).toHaveBeenCalledWith(
      expect.objectContaining({ title: '扫损反转', type: 'warning' })
    );
  });

  it('retains the last good dataset for a mismatched publish and retries that same manifest on the next poll', async () => {
    vi.useFakeTimers();
    const store = useAlpharsixStore();
    let runId = 'initial';
    let matrixRunId = runId;
    let publishedMs = 1000;
    mockFetchDataJson.mockImplementation(async (path: string) => {
      if (path === 'manifest.json') return { runId, updatedAtUtcMs: publishedMs, symbols: [] };
      if (path === 'matrix_snapshots.json') return { runId: matrixRunId, frames: [], latestBySymbol: {} };
      return null;
    });
    try {
      expect(await store.refreshActiveDataset()).toBe(true);
      store.setLivePollSec(1);
      runId = 'next';
      publishedMs = 2000;
      await vi.advanceTimersByTimeAsync(1000);
      expect(store.liveDatasetRefreshFailed).toBe(true);
      expect(store.manifest.runId).toBe('initial');
      expect(store.matrixData.runId).toBe('initial');
      expect(store.lastLiveSyncUtcMs).toBe(1000);
      expect(store.datasetVersion).toBe(1);
      matrixRunId = 'next';
      await vi.advanceTimersByTimeAsync(1000);
      expect(store.liveDatasetRefreshFailed).toBe(false);
      expect(store.manifest.runId).toBe('next');
      expect(store.matrixData.runId).toBe('next');
      expect(store.lastLiveSyncUtcMs).toBe(2000);
      expect(store.datasetVersion).toBe(2);
    } finally {
      store.dispose();
      vi.useRealTimers();
    }
  });

  it('marks an offline first load as failed without inventing a snapshot or timestamp', async () => {
    const store = useAlpharsixStore();
    mockFetchDataJson.mockRejectedValueOnce(new Error('offline'));
    expect(await store.refreshActiveDataset()).toBe(false);
    expect(store.liveDatasetRefreshFailed).toBe(true);
    expect(store.manifest).toBeNull();
    expect(store.matrixData).toBeNull();
    expect(store.lastLiveSyncUtcMs).toBe(0);
    expect(store.datasetVersion).toBe(0);
  });

  it('ignores the late matrix from an older overlapping refresh', async () => {
    const store = useAlpharsixStore();
    let generation = 1;
    let releaseOld!: (value: unknown) => void;
    const pendingOld = new Promise((resolve) => { releaseOld = resolve; });
    mockFetchDataJson.mockImplementation(async (path: string) => {
      if (path === 'manifest.json') return { runId: `run-${generation}`, updatedAtUtcMs: generation * 1000, symbols: [] };
      if (path === 'matrix_snapshots.json') return generation === 1
        ? pendingOld : { runId: 'run-2', frames: [], latestBySymbol: {} };
      return null;
    });
    const older = store.refreshActiveDataset();
    await Promise.resolve();
    generation = 2;
    expect(await store.refreshActiveDataset()).toBe(true);
    releaseOld({ runId: 'run-1', frames: [], latestBySymbol: {} });
    expect(await older).toBe(false);
    expect(store.liveDatasetRefreshFailed).toBe(false);
    expect(store.manifest.runId).toBe('run-2');
    expect(store.matrixData.runId).toBe('run-2');
    expect(store.lastLiveSyncUtcMs).toBe(2000);
    expect(store.datasetVersion).toBe(1);
  });

  it('pins static panels and rejects a late AI array when a newer generation commits', async () => {
    const store = useAlpharsixStore();
    store.apiOnline = true;
    const a = 'a'.repeat(32);
    const b = 'b'.repeat(32);
    let current = a;
    let done!: (rows: unknown[]) => void;
    let aiStarted!: () => void;
    const started = new Promise<void>(resolve => { aiStarted = resolve; });
    const pending = new Promise(resolve => { done = resolve; });
    mockApiRequest.mockResolvedValue({ runId: 'wrong-api-run', analytics: { stale: true } });
    mockFetchDataJson.mockImplementation(async (path: string) => {
      if (path === 'manifest.json') return { generation: current, runId: current, symbols: [{ symbol: 'XAUUSD' }],
        updatedAtUtcMs: current === a ? 1000 : 2000 };
      const [, id, ...rest] = path.split('/');
      const file = rest.join('/');
      if (file === 'matrix_snapshots.json') return { runId: id, frames: [], latestBySymbol: {} };
      if (file === 'cross_symbol_analytics.json') return { runId: id, analytics: { pinned: id } };
      if (file === 'XAUUSD/ai_assessments.json') {
        if (id === a) { aiStarted(); return pending; }
        return [{ id: b }];
      }
      return null;
    });
    const older = store.refreshActiveDataset();
    await started;
    current = b;
    expect(await store.refreshActiveDataset()).toBe(true);
    done([{ id: a }]);
    await older;
    expect(store.manifest.generation).toBe(b);
    expect(store.crossAnalytics).toEqual({ pinned: b });
    expect(store.allAiAssessments.XAUUSD).toEqual([{ id: b }]);
    expect(mockFetchDataJson.mock.calls.slice(1).map(([path]) => path)
      .filter(path => path !== 'manifest.json').every(path => /^generations\/[ab]{32}\//.test(path))).toBe(true);
  });

  it('computes task, MT5 account and imminent gold calendar summaries accurately', () => {
    const store = useAlpharsixStore();
    const now = Date.now();

    store.tasks = [
      { taskId: 't1', status: 'RUNNING' },
      { taskId: 't2', status: 'QUEUED' },
      { taskId: 't3', status: 'COMPLETED' }
    ];
    expect(store.runningTaskCount).toBe(2);

    store.mt5Overview = {
      activeAccount: {
        accountId: 'acc-1',
        online: true,
        openPositionsCount: 3,
        floatingPnl: 245.5
      }
    };
    expect(store.mt5Online).toBe(true);
    expect(store.mt5OpenPositionsCount).toBe(3);
    expect(store.mt5FloatingPnl).toBe(245.5);

    store.calendarEvents = [
      { eventId: 'e1', eventName: 'CPI', importance: 'MEDIUM', affectedSymbols: ['XAUUSD'], eventUtcMs: now + 3600_000 },
      { eventId: 'e2', eventName: 'NFP', importance: 'HIGH', affectedSymbols: ['XAUUSD'], eventUtcMs: now + 7200_000 },
      { eventId: 'e3', eventName: 'BOJ', importance: 'HIGH', affectedSymbols: ['USDJPY'], eventUtcMs: now + 1800_000 }
    ];
    expect(store.imminent24hGoldCount).toBe(1);
    expect(store.nextMajorGoldEvent?.eventId).toBe('e2');
  });

  it('caches per-symbol metrics summary after first fetch', async () => {
    const store = useAlpharsixStore();
    mockFetchDataJson.mockResolvedValue({ symbol: 'XAUUSD', accuracy: 0.78 });

    const first = await store.getSymbolMetrics('XAUUSD');
    const second = await store.getSymbolMetrics('XAUUSD');

    expect(first).toEqual({ symbol: 'XAUUSD', accuracy: 0.78 });
    expect(second).toBe(first);
    expect(mockFetchDataJson).toHaveBeenCalledTimes(1);
  });

  it('throttles redundant manifest polling when SSE is healthy and resumes full cadence on disconnect', async () => {
    vi.useFakeTimers();
    const store = useAlpharsixStore();
    let manifestCalls = 0;
    mockFetchDataJson.mockImplementation(async (path: string) => {
      if (path === 'manifest.json') {
        manifestCalls++;
        return { runId: 'run-1', updatedAtUtcMs: 1000, symbols: [] };
      }
      if (path === 'matrix_snapshots.json') return { runId: 'run-1', frames: [], latestBySymbol: {} };
      return null;
    });
    try {
      expect(await store.refreshActiveDataset()).toBe(true);
      manifestCalls = 0;
      store.sseConnected = true;
      store.setLivePollSec(1);

      await vi.advanceTimersByTimeAsync(3000);
      expect(manifestCalls).toBe(0);

      await vi.advanceTimersByTimeAsync(1000);
      expect(manifestCalls).toBe(1);

      store.sseConnected = false;
      await vi.advanceTimersByTimeAsync(2000);
      expect(manifestCalls).toBe(3);
    } finally {
      store.dispose();
      vi.useRealTimers();
    }
  });
});
