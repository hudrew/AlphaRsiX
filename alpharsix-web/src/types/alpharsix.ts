/**
 * Core TypeScript domain types for the AlphaRsiX web control plane.
 * Structured sub-interfaces provide strong autocomplete & contract clarity while
 * preserving index signatures for forward-compatible backend payloads.
 */

export type SystemStatusState = 'UNCHECKED' | 'REACHABLE' | 'UNREACHABLE' | 'UNAUTHORIZED';

export type AlertStatus = 'ACTIVE' | 'ACKNOWLEDGED' | 'DISMISSED';

export interface DataSourceHealthInfo {
  status?: 'HEALTHY' | 'DEGRADED' | 'UNHEALTHY' | 'DISABLED' | 'UNKNOWN' | string;
  latencyMs?: number | null;
  lastError?: string | null;
  checkedAtUtcMs?: number | null;
  [key: string]: unknown;
}

export interface ActiveKlineSourceInfo {
  id?: string;
  name?: string;
  provider?: string;
  type?: string;
  status?: string;
  latencyMs?: number | null;
  autoSwitchEnabled?: boolean;
  [key: string]: unknown;
}

export interface MarketPipelineInfo {
  mode?: string;
  state?: string;
  activeFeed?: string;
  lastTickUtcMs?: number | null;
  [key: string]: unknown;
}

export interface LiveSyncSchedulerInfo {
  enabled?: boolean;
  intervalSec?: number;
  lastRunUtcMs?: number | null;
  lastStatus?: string;
  [key: string]: unknown;
}

export interface SystemStatus {
  status?: string;
  framework?: string;
  bindHost?: string;
  authEnabled?: boolean;
  utcNowIso?: string;
  utcNowMs?: number;
  uptimeSec?: number;
  javaVersion?: string;
  timezone?: string;
  engineVersion?: string;
  currentConfigHash?: string;
  heapUsedMb?: number;
  heapMaxMb?: number;
  instrumentCount?: number;
  aiMode?: string;
  aiActiveModelId?: string;
  aiProvider?: string;
  aiModel?: string;
  aiCacheEntries?: number;
  runningTasks?: number;
  totalTasks?: number;
  activeRunId?: string;
  activeRunSymbols?: string[];
  marketPipeline?: MarketPipelineInfo;
  liveSyncScheduler?: LiveSyncSchedulerInfo;
  taskQueue?: Record<string, any>;
  storage?: Record<string, any>;
  activeKlineSource?: ActiveKlineSourceInfo;
  redis?: Record<string, any>;
  notificationPersistence?: Record<string, any>;
  sseClients?: number;
  logCounts?: Record<string, number>;
  paths?: Record<string, string>;
  [key: string]: any;
}

export interface ManifestSymbolEntry {
  symbol: string;
  [key: string]: any;
}

export interface DashboardManifest {
  runId?: string;
  generation?: string;
  updatedAtUtcMs?: number;
  createdAtUtcMs?: number;
  aiMode?: string;
  symbols?: ManifestSymbolEntry[];
  marketDataBySymbol?: Record<string, any>;
  [key: string]: any;
}

export interface MatrixData {
  runId?: string;
  tickProvenance?: string;
  frames?: Array<Record<string, any>>;
  latestBySymbol?: Record<string, any>;
  [key: string]: any;
}

export interface LiveAlert {
  alertId: string;
  symbol?: string;
  timeframe?: string;
  severity?: string;
  category?: string;
  title?: string;
  message?: string;
  utcMs?: number;
  utcTimestampMs?: number;
  triggerPrice?: number;
  alpharsixAligned?: boolean;
  [key: string]: any;
}

export interface AlertConfig {
  enabled?: boolean;
  monitoredSymbols?: string[];
  monitoredTimeframes?: string[];
  minSeverity?: string;
  [key: string]: any;
}

export interface AlertPersistenceInfo {
  backend?: string;
  databaseEnabled?: boolean;
  [key: string]: any;
}

export interface BacktestTask {
  taskId: string;
  symbols?: string[];
  sourceMode?: string;
  aiMode?: string;
  demoHours?: number;
  threads?: number;
  createdAtUtcMs?: number;
  status: string;
  runId?: string;
  configHash?: string;
  inputFingerprint?: string;
  startedAtUtcMs?: number;
  finishedAtUtcMs?: number;
  errorMessage?: string;
  logs?: string[];
  [key: string]: any;
}

export interface RunSummary {
  runId: string;
  [key: string]: any;
}

export interface InstrumentSpec {
  symbol: string;
  assetClass?: string;
  profile?: string;
  baseCurrency?: string;
  quoteCurrency?: string;
  pipSize?: number;
  contractSize?: number;
  [key: string]: any;
}

export interface CalendarEvent {
  eventId?: string;
  currency?: string;
  country?: string;
  importance?: string;
  eventName?: string;
  eventUtcMs: number;
  affectedSymbols?: string[];
  actual?: string;
  forecast?: string;
  previous?: string;
  [key: string]: any;
}

export interface CalendarMeta {
  csvPath?: string;
  blackoutBeforeSec?: number;
  blackoutAfterSec?: number;
  upcomingHighGoldCount?: number;
  imminent24hGoldCount?: number;
}

export interface DataSourceItem {
  id: string;
  name?: string;
  provider?: string;
  type?: string;
  priority?: number;
  active?: boolean;
  enabled?: boolean;
  healthy?: boolean;
  status?: string;
  latencyMs?: number | null;
  health?: DataSourceHealthInfo;
  [key: string]: any;
}

export interface DataSourcesState {
  activeSourceId?: string;
  activeSource?: ActiveKlineSourceInfo | null;
  autoSwitchEnabled?: boolean;
  sources?: DataSourceItem[];
  [key: string]: any;
}

export interface Mt5AccountSummary {
  accountId: string;
  online?: boolean;
  openPositionsCount?: number;
  floatingPnl?: number;
  balance?: number;
  equity?: number;
  [key: string]: any;
}

export interface Mt5StrategyItem {
  strategyId?: string;
  name?: string;
  symbol?: string;
  magicNumber?: number;
  desiredMode?: string;
  effectiveMode?: string;
  [key: string]: any;
}

export interface Mt5GlobalSettings {
  globalSwitch?: string;
  dailyLossGuardUsd?: number;
  dailyLossGuardPct?: number;
  [key: string]: any;
}

export interface Mt5Overview {
  activeAccount?: Mt5AccountSummary | null;
  accounts?: Mt5AccountSummary[];
  strategies?: Mt5StrategyItem[];
  global?: Mt5GlobalSettings;
  mockEnabled?: boolean;
  [key: string]: any;
}

export interface MacroFactorItem {
  code?: string;
  name?: string;
  value?: number | null;
  changePct?: number | null;
  bias?: string;
  [key: string]: any;
}

export interface MacroContext {
  updatedAtUtcMs?: number;
  stale?: boolean;
  alpharsixLabel?: string;
  factors?: MacroFactorItem[];
  symbolMacroBias?: Record<string, any>;
  [key: string]: any;
}

export interface SessionBriefing {
  id?: string;
  session?: string;
  symbol?: string;
  createdAtUtcMs?: number;
  [key: string]: any;
}
