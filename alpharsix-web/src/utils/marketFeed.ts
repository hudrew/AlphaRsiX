export interface MarketFeedQuote {
  sourceId: string;
  sourceName: string;
  status: 'LIVE' | 'MARKET_CLOSED' | 'OFFLINE' | 'STALE' | 'INVALID_TIMESTAMP' | 'UNAVAILABLE';
  lastBarUtcMs: number | null;
  fallback: boolean;
  spreadSource?: 'MT5_QUOTE' | 'CONFIG_DEFAULT' | null;
  spreadPrice?: number | null;
  warmupStatus?: 'MISSING' | 'PARTIAL' | 'AVAILABLE' | null;
}
