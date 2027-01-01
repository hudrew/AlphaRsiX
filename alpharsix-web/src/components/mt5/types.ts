export interface Mt5TradingConfig {
  configVersion?: number;
  globalMode?: string;
  mockEnabled?: boolean;
  maxDailyLossUsd?: number;
  maxDailyLossPct?: number;
  autoPauseOnDailyLoss?: boolean;
  heartbeatTimeoutSec?: number;
  controlRearmRequired?: boolean;
  controlRearmAvailable?: boolean;
  [key: string]: unknown;
}

export interface Mt5TradingAccount {
  accountId: string;
  accountMode?: string;
  online?: boolean;
  heartbeatAgeSec?: number;
  currency?: string;
  broker?: string;
  server?: string;
  bridgeVersion?: string;
  balance?: number;
  equity?: number;
  margin?: number;
  freeMargin?: number;
  marginLevel?: number;
  floatingPnl?: number;
  todayRealizedPnl?: number;
  todayTotalPnl?: number;
  todayTrades?: number;
  todayWinRate?: number | null;
  todayWinCount?: number;
  todayLossCount?: number;
  openPositionsCount?: number;
  totalLots?: number;
  dailyLossBreached?: boolean;
  [key: string]: unknown;
}

export interface Mt5StrategyAlpharsixState {
  alpharsix: string;
  direction?: string;
}

export interface Mt5TradingStrategy {
  strategyId: string;
  name: string;
  magicNumber: number;
  globalVarKey?: string;
  symbol: string;
  accountId?: string;
  desiredMode: string;
  effectiveMode: string;
  effectiveReason?: string;
  syncStatus: string;
  haltAutoPause?: boolean;
  alpharsixTimeframe?: string;
  allowedAlpharsixs?: string[];
  symbolAlpharsixs?: Record<string, Mt5StrategyAlpharsixState>;
  dailyLossLimitUsd?: number;
  floatingPnl?: number;
  openPositionsCount?: number;
  netLots?: number;
  todayRealizedPnl?: number;
  todayTrades?: number;
  todayWinRate?: number | null;
  notes?: string;
  [key: string]: unknown;
}

export interface Mt5OpenPosition {
  ticket: string | number;
  symbol: string;
  side: string;
  volume: number;
  openPrice: number;
  currentPrice: number;
  sl: number;
  tp: number;
  strategyName?: string;
  magicNumber: number;
  swap?: number;
  commission?: number;
  holdingSec?: number;
  netPnl?: number;
  pips?: number;
  comment?: string;
  [key: string]: unknown;
}

export interface Mt5SymbolExposure {
  symbol: string;
  buyLots?: number;
  sellLots?: number;
  netLots?: number;
  floatingPnl?: number;
  [key: string]: unknown;
}

export interface Mt5ClosedDeal {
  dealTicket: string | number;
  closeTimeUtcMs: number;
  symbol: string;
  side: string;
  volume: number;
  closePrice: number;
  strategyName?: string;
  magicNumber: number;
  netPnl?: number;
  comment?: string;
  [key: string]: unknown;
}

export interface Mt5EquityPoint {
  utcMs: number;
  floatingPnl?: number;
  totalDailyPnl?: number;
  [key: string]: unknown;
}

export interface Mt5AuditEntry {
  utcMs: number;
  actor: string;
  action: string;
  target?: string;
  beforeState?: string;
  afterState?: string;
  reason?: string;
  [key: string]: unknown;
}

export interface Mt5TradingOverview {
  config?: Mt5TradingConfig;
  accounts?: Mt5TradingAccount[];
  activeAccount?: Mt5TradingAccount | null;
  strategies?: Mt5TradingStrategy[];
  positions?: Mt5OpenPosition[];
  symbolExposure?: Mt5SymbolExposure[];
  closedDealsToday?: Mt5ClosedDeal[];
  equityCurve?: Mt5EquityPoint[];
  auditLog?: Mt5AuditEntry[];
  [key: string]: unknown;
}

export interface Mt5StrategyFormState {
  name: string;
  magicNumber: number;
  symbol: string;
  accountId: string;
  desiredMode: string;
  haltAutoPause: boolean;
  alpharsixTimeframe: string;
  allowedAlpharsixs: string[];
  dailyLossLimitUsd: number;
  notes: string;
}

export interface Mt5RiskFormState {
  maxDailyLossUsd: number;
  maxDailyLossPct: number;
  autoPauseOnDailyLoss: boolean;
  heartbeatTimeoutSec: number;
  bridgeToken: string;
}

export type Mt5ToolboxTab = 'trade' | 'exposure' | 'history' | 'journal';
