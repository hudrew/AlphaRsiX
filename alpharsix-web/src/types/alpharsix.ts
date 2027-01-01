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

export interface MarketPipelineSymbol {
  symbol: string;
  state: string;
  sourceName?: string;
  sourceId?: string;
  fallback?: boolean;
  lastBarUtcMs?: number | null;
  quoteAgeSec?: number | null;
  [key: string]: unknown;
}

export interface MarketPipelineInfo {
  mode?: string;
  state?: string;
  activeFeed?: string;
  lastTickUtcMs?: number | null;
  generation?: string | null;
  runId?: string | null;
  publishedAtUtcMs?: number | null;
  publicationState?: string;
  symbols?: MarketPipelineSymbol[];
  [key: string]: unknown;
}

export interface LiveSyncSchedulerInfo {
  enabled?: boolean;
  intervalSec?: number;
  lastRunUtcMs?: number | null;
  lastSuccessUtcIso?: string | null;
  lastStatus?: string;
  [key: string]: unknown;
}

export interface TaskQueueInfo {
  pending?: number;
  queued?: number;
  running?: number;
  completed?: number;
  failed?: number;
  oldestQueuedUtcMs?: number | null;
  oldestRunningUtcMs?: number | null;
  [key: string]: unknown;
}

export interface StorageInfo {
  mode?: string;
  healthy?: boolean;
  databaseEnabled?: boolean;
  output?: {
    usableBytes?: number;
    totalBytes?: number;
    [key: string]: unknown;
  };
  [key: string]: unknown;
}

export interface RedisInfo {
  enabled?: boolean;
  connected?: boolean;
  latencyMs?: number | null;
  [key: string]: unknown;
}

export interface NotificationPersistenceInfo {
  backend?: string;
  databaseEnabled?: boolean;
  durableDatabase?: boolean;
  healthStatus?: string;
  warnings?: string[];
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
  taskQueue?: TaskQueueInfo;
  storage?: StorageInfo;
  activeKlineSource?: ActiveKlineSourceInfo;
  redis?: RedisInfo;
  notificationPersistence?: NotificationPersistenceInfo;
  sseClients?: number;
  logCounts?: Record<string, number>;
  paths?: Record<string, string>;
  [key: string]: unknown;
}

export interface ManifestSymbolEntry {
  symbol: string;
  assetClass?: string;
  profile?: string;
  latestPrice?: number;
  totalEvents?: number;
  aiAssessmentsCount?: number;
  [key: string]: unknown;
}

export interface DashboardManifest {
  runId?: string;
  generation?: string;
  updatedAtUtcMs?: number;
  createdAtUtcMs?: number;
  aiMode?: string;
  configHash?: string;
  symbols?: ManifestSymbolEntry[];
  marketDataBySymbol?: Record<string, Record<string, unknown>>;
  [key: string]: unknown;
}

export interface MatrixData {
  runId?: string;
  tickProvenance?: string;
  frames?: Array<Record<string, unknown>>;
  latestBySymbol?: Record<string, Record<string, unknown>>;
  [key: string]: unknown;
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
  alpharsixContext?: string;
  [key: string]: unknown;
}

export interface AlertConfig {
  enabled?: boolean;
  cooldownSec?: number;
  monitoredSymbols?: string[];
  monitoredTimeframes?: string[];
  minSeverity?: string;
  enableEmaCross?: boolean;
  enableMacdCross?: boolean;
  enableRsiExtreme?: boolean;
  enableKdjCross?: boolean;
  enableBollBreakout?: boolean;
  enableBollSqueeze?: boolean;
  enablePocBreakout?: boolean;
  enableVolumeSpike?: boolean;
  enableAlpharsixResonance?: boolean;
  enableCapitalBomb?: boolean;
  enableKeyLevelBreakout?: boolean;
  enableLiquiditySweep?: boolean;
  keyLevelMinStrength?: number;
  quietHoursEnabled?: boolean;
  quietHoursStartBjt?: number;
  quietHoursEndBjt?: number;
  quietHoursAllowHigh?: boolean;
  webhookEnabled?: boolean;
  webhookUrl?: string;
  [key: string]: unknown;
}

export interface AlertPersistenceInfo {
  backend?: string;
  databaseEnabled?: boolean;
  durableDatabase?: boolean;
  healthStatus?: string;
  warnings?: string[];
  lastSavedUtcMs?: number;
  [key: string]: unknown;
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
  [key: string]: unknown;
}

export interface RunSummary {
  runId: string;
  active?: boolean;
  configHash?: string;
  aiMode?: string;
  createdAtUtcMs?: number;
  symbols?: ManifestSymbolEntry[];
  [key: string]: unknown;
}

export interface InstrumentSpec {
  symbol: string;
  assetClass?: string;
  profile?: string;
  baseCurrency?: string;
  quoteCurrency?: string;
  affectedNewsCurrencies?: string[];
  pipSize?: number;
  contractSize?: number;
  quoteToUsdFallbackRate?: number;
  commissionPerLotUsd?: number;
  maxAbsoluteSpreadPips?: number;
  defaultSlippageNormalPips?: number;
  defaultSlippageStressPips?: number;
  [key: string]: unknown;
}

export interface CalendarEvent {
  eventId?: string;
  currency?: string;
  country?: string;
  category?: string;
  importance?: string;
  eventName?: string;
  eventUtcMs: number;
  blackoutStartUtcMs?: number;
  blackoutEndUtcMs?: number;
  goldSensitivity?: string;
  goldImpactMode?: string;
  surpriseDirection?: string;
  source?: string;
  notes?: string;
  affectedSymbols?: string[];
  actual?: string;
  forecast?: string;
  previous?: string;
  [key: string]: unknown;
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
  [key: string]: unknown;
}

export interface DataSourcesState {
  activeSourceId?: string;
  activeSource?: ActiveKlineSourceInfo | null;
  autoSwitchEnabled?: boolean;
  sources?: DataSourceItem[];
  [key: string]: unknown;
}

export interface Mt5AccountSummary {
  accountId: string;
  broker?: string;
  server?: string;
  currency?: string;
  leverage?: number;
  online?: boolean;
  openPositionsCount?: number;
  floatingPnl?: number;
  dailyRealizedPnl?: number;
  balance?: number;
  equity?: number;
  margin?: number;
  freeMargin?: number;
  marginLevel?: number;
  lastHeartbeatUtcMs?: number;
  [key: string]: unknown;
}

export interface Mt5StrategyItem {
  strategyId?: string;
  name?: string;
  symbol?: string;
  magicNumber?: number;
  desiredMode?: string;
  effectiveMode?: string;
  timeframe?: string;
  notes?: string;
  [key: string]: unknown;
}

export interface Mt5GlobalSettings {
  globalSwitch?: string;
  dailyLossGuardUsd?: number;
  dailyLossGuardPct?: number;
  autoHaltOnMicro?: boolean;
  [key: string]: unknown;
}

export interface Mt5Overview {
  activeAccount?: Mt5AccountSummary | null;
  accounts?: Mt5AccountSummary[];
  strategies?: Mt5StrategyItem[];
  global?: Mt5GlobalSettings;
  mockEnabled?: boolean;
  positions?: Array<Record<string, unknown>>;
  recentAudits?: Array<Record<string, unknown>>;
  [key: string]: unknown;
}

export interface MacroFactorItem {
  code?: string;
  name?: string;
  yahooSymbol?: string;
  ok?: boolean;
  price?: number | null;
  value?: number | null;
  changePct?: number | null;
  decimals?: number;
  unit?: string;
  error?: string;
  bias?: string;
  [key: string]: unknown;
}

export interface SymbolMacroBiasInfo {
  bias?: string;
  score?: number;
  label?: string;
  summary?: string;
  [key: string]: unknown;
}

export interface MacroContext {
  updatedAtUtcMs?: number;
  stale?: boolean;
  alpharsixCode?: string;
  alpharsixLabel?: string;
  summary?: string;
  factors?: MacroFactorItem[];
  symbolMacroBias?: Record<string, SymbolMacroBiasInfo>;
  [key: string]: unknown;
}

export interface SessionBriefing {
  id?: string;
  briefingId?: string;
  session?: string;
  sessionLabel?: string;
  symbol?: string;
  dateBjt?: string;
  createdAtUtcMs?: number;
  generatedAtUtcMs?: number;
  generatedAtBjt?: string;
  generatedBy?: string;
  fromCache?: boolean;
  marketBias?: string;
  biasLabel?: string;
  direction?: string;
  bias?: string;
  title?: string;
  headline?: string;
  summary?: string;
  executiveSummary?: string;
  macroThemeCn?: string;
  keyFocusPoints?: string[];
  bullScenarioCn?: string;
  bearScenarioCn?: string;
  riskWarningCn?: string;
  riskNote?: string;
  [key: string]: unknown;
}

export interface IndicatorRadarCell {
  emaAlignment: string;
  rsi14: number;
  macdLine: number;
  macdSignal: number;
  macdHist: number;
  kdjJ: number;
  bollSqueeze: boolean;
  bollWidthPct: number;
  volumeRatio: number;
  pocPrice?: number;
  close?: number;
  [key: string]: unknown;
}

export interface IndicatorRadarKeyLevelZone {
  centerPrice: number;
  role: string;
  strength: number;
  summary: string;
  [key: string]: unknown;
}

export interface IndicatorRadarSweepZone {
  code: string;
  price: number;
  role: string;
  [key: string]: unknown;
}

export interface IndicatorRadarSymbolKeyLevels {
  referencePrice?: number;
  bullBearPivot?: number;
  confluenceZones?: IndicatorRadarKeyLevelZone[];
  sweepZones?: IndicatorRadarSweepZone[];
  [key: string]: unknown;
}

export interface IndicatorRadarData {
  runId?: string;
  symbols?: Record<string, Record<string, IndicatorRadarCell>>;
  keyLevelsBySymbol?: Record<string, IndicatorRadarSymbolKeyLevels>;
  [key: string]: unknown;
}

export interface ForecastSynthesisInfo {
  status?: string;
  bias?: string;
  score?: number;
  confidence?: number;
  calendarRiskLevel?: string;
  sourceMidprice?: number | string;
  keySupport?: number | string;
  keyResistance?: number | string;
  keyLevelRoomAtr?: number;
  [key: string]: unknown;
}

export interface CrossSymbolOpportunity {
  symbol: string;
  bias?: string;
  direction?: string;
  executionHaltActive?: boolean;
  clarityScore: number;
  setupType?: string;
  recommendedTf: string;
  overallAlignmentScore: number;
  referencePrice?: number | string;
  nearestSupport?: number | string;
  nearestResistance?: number | string;
  roomToTargetAtr?: number;
  headline?: string;
  alpharsix?: string;
  reasons?: string[];
  forecastSynthesis?: ForecastSynthesisInfo | null;
  [key: string]: unknown;
}

export interface CurrencyStrengthRow {
  currency: string;
  pairCount: number;
  score: number;
  [key: string]: unknown;
}

export interface HighCorrelationPair {
  symbolA: string;
  symbolB: string;
  relation: string;
  correlation: number;
  overlappingBars: number;
  [key: string]: unknown;
}

export interface CrossSymbolCorrelationMatrix {
  timeframe?: string;
  symbols?: string[];
  matrix?: number[][];
  highCorrelationPairs?: HighCorrelationPair[];
  [key: string]: unknown;
}

export interface CrossSymbolAnalytics {
  symbolCount: number;
  strongestPairHint?: string;
  opportunities?: CrossSymbolOpportunity[];
  currencyStrengthByTf?: Record<string, CurrencyStrengthRow[]>;
  correlationMatrix?: CrossSymbolCorrelationMatrix;
  [key: string]: unknown;
}

export interface Mt5BacktestConfigDefaults {
  symbol: string;
  timeframe: string;
  model: number;
  deposit: number;
  currency: string;
  leverage: string;
  spread: number;
  visual: boolean;
  [key: string]: unknown;
}

export interface Mt5BacktestConfigForm {
  autoArchiveEnabled: boolean;
  autoArchiveFromAgentRuns: boolean;
  autoArchiveFromWatcher: boolean;
  autoTriggerAiReview: boolean;
  autoArchiveMinTrades: number;
  autoArchiveMinProfitFactor: number;
  maxAutoArchivesRetained: number;
  autoArchiveRetentionDays: number;
  agentToken: string;
  agentHeartbeatTimeoutSec: number;
  curveSampleIntervalSec: number;
  curveTimeZoneMode: string;
  curveFixedOffsetHours: number;
  curveZoneId: string;
  defaults?: Mt5BacktestConfigDefaults;
  [key: string]: unknown;
}
