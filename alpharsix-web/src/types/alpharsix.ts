/**
 * Core TypeScript domain types for the AlphaRsiX web control plane.
 * Index signatures preserve compatibility with evolving backend payloads while
 * providing strict typing for all primary fields.
 */

export type SystemStatusState = 'UNCHECKED' | 'REACHABLE' | 'UNREACHABLE' | 'UNAUTHORIZED';

export type AlertStatus = 'ACTIVE' | 'ACKNOWLEDGED' | 'DISMISSED';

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
  marketPipeline?: Record<string, any>;
  liveSyncScheduler?: Record<string, any>;
  taskQueue?: Record<string, any>;
  storage?: Record<string, any>;
  activeKlineSource?: Record<string, any>;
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
  enabled?: boolean;
  healthy?: boolean;
  [key: string]: any;
}

export interface DataSourcesState {
  activeSourceId?: string;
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

export interface Mt5Overview {
  activeAccount?: Mt5AccountSummary | null;
  accounts?: Mt5AccountSummary[];
  strategies?: Array<Record<string, any>>;
  global?: Record<string, any>;
  mockEnabled?: boolean;
  [key: string]: any;
}

export interface MacroContext {
  updatedAtUtcMs?: number;
  stale?: boolean;
  alpharsixLabel?: string;
  factors?: Array<Record<string, any>>;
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
