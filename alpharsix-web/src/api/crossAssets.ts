import { apiRequest } from '@/api/client';

export const crossAssetDefinitions = [
  { id: 'DXY', title: '美元指数' },
  { id: 'US10Y', title: '美债 10Y' },
  { id: 'XAGUSD', title: '白银' },
  { id: 'WTI', title: 'WTI 原油' },
  { id: 'NASDAQ', title: '纳指' },
] as const;
export const crossHorizons = [5, 15, 60] as const;
export type AssetId = (typeof crossAssetDefinitions)[number]['id'];
export type CrossWindow = 'session' | '5' | '15' | '60';
export type QuoteState = 'LIVE' | 'DELAYED' | 'STALE' | 'CLOSED' | 'UNKNOWN' | 'OFFLINE';
export interface QuoteMove { change: number | null; state: QuoteState }
export interface CrossQuote extends QuoteMove {
  id: AssetId;
  name: string;
  kind: string;
  value: number | null;
  unit: string;
  changeUnit: string;
  quoteTimeUtcMs: number | null;
  receivedAtUtcMs: number | null;
  availableAtUtcMs: number | null;
  source: string;
  contract: string;
  reference: string;
  windows: Partial<Record<Exclude<CrossWindow, 'session'>, QuoteMove>>;
}
export interface CrossShadow {
  horizonMinutes: (typeof crossHorizons)[number];
  state: string;
  bias: string;
  issuedAtUtcMs: number | null;
  maturityUtcMs: number | null;
  reason: string;
  drivers: string[];
}
export const INGRESS_STATES = {
  AVAILABLE: '已收到采集发布',
  UNCONFIGURED: '未配置外部采集',
  NO_PUBLICATION: '尚未收到发布',
  INVALID_PUBLICATION: '发布未通过校验',
  STALE: '发布已过期',
  UNKNOWN: '状态未知',
} as const;
export const INGRESS_REASONS = {
  UNKNOWN: '原因未知',
  UNCONFIGURED: '未配置外部采集',
  NO_PUBLICATION: '尚未收到发布',
  INVALID_PUBLICATION: '发布未通过校验',
  NO_TICK: '尚无此品种报价',
  INVALID_ROW: '报价未通过校验',
  OUT_OF_ORDER: '报价时间顺序异常',
  IDENTITY_MISMATCH: '报价来源或合约不一致',
  DUPLICATE_ASSET: '同一品种重复上报',
  SESSION_UNVERIFIED: '交易时段未核实',
  LATENCY_UNVERIFIED: '报价延迟未核实',
  REALTIME_DISABLED: '未启用实时权限',
  PROVIDER_DELAYED: '上游提供延迟报价',
  QUOTE_STALE: '报价已过期',
  PUBLICATION_STALE: '发布已过期',
  MARKET_CLOSED: '市场休市',
  OK: '该品种已通过采集校验',
} as const;
export interface IngressQuote {
  id: AssetId;
  state: QuoteState | 'REJECTED' | 'UNAVAILABLE';
  reason: keyof typeof INGRESS_REASONS;
  quoteAgeMs: number | null;
}
export interface IngressStatus {
  state: keyof typeof INGRESS_STATES;
  publicationAgeMs: number | null;
  rejectedRows: number | null;
  quotes: IngressQuote[];
}
export interface CrossSnapshot {
  asOfUtcMs: number | null;
  generation: string;
  quotes: CrossQuote[];
  predictions: CrossShadow[];
  ingress: IngressStatus | null;
}

const knownStates = new Set<QuoteState>(['LIVE', 'DELAYED', 'STALE', 'CLOSED', 'UNKNOWN', 'OFFLINE']);
const knownAssets = new Set<string>(crossAssetDefinitions.map(a => a.id));
const rec = (x: unknown): Record<string, unknown> =>
  x != null && typeof x === 'object' && !Array.isArray(x) ? x as Record<string, unknown> : {};
const txt = (s: unknown, limit = 120) => typeof s === 'string' ? s.trim().slice(0, limit) : '';
const num = (n: unknown) => typeof n === 'number' && Number.isFinite(n) ? n : null;
const timestamp = (v: unknown) => {
  const n = num(v);
  return n !== null && Number.isSafeInteger(n) && n > 0 && n < 253402300799999 ? n : null;
};
const quoteState = (v: unknown): QuoteState => knownStates.has(v as QuoteState) ? v as QuoteState : 'UNKNOWN';

function boundedWhole(v: unknown, max: number): number | null {
  return typeof v === 'number' && Number.isSafeInteger(v) && v >= 0 && v <= max ? v : null;
}
function knownKey<T extends object>(labels: T, candidate: unknown, fallback: keyof T): keyof T {
  return typeof candidate === 'string' && Object.prototype.hasOwnProperty.call(labels, candidate) ? candidate as keyof T : fallback;
}
function parseIngress(raw: unknown): IngressStatus | null {
  if (raw == null || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const r = rec(raw);
  const rows = new Map<AssetId, IngressQuote>();
  if (Array.isArray(r.quotes)) for (const v of r.quotes.slice(0, 15)) {
    const q = rec(v);
    const id = txt(q.id) as AssetId;
    if (!knownAssets.has(id) || rows.has(id)) continue;
    rows.set(id, {
      id, state: q.state === 'REJECTED' || q.state === 'UNAVAILABLE' ? q.state : quoteState(q.state), reason: knownKey(INGRESS_REASONS, q.reason, 'UNKNOWN'),
      quoteAgeMs: boundedWhole(q.quoteAgeMs, 30 * 24 * 3600000),
    });
  }
  return {
    state: knownKey(INGRESS_STATES, r.state, 'UNKNOWN'),
    publicationAgeMs: boundedWhole(r.publicationAgeMs, 30 * 24 * 3600000),
    rejectedRows: boundedWhole(r.rejectedRows, 10000),
    quotes: [...rows.values()],
  };
}

export function isGoldChartSymbol(symbol: unknown): boolean {
  return typeof symbol === 'string' && (
    /^XAUUSD(?:[._-][A-Z0-9]{1,12})?$/i.test(symbol.trim())
    || /^XAUUSD[CMR]$/i.test(symbol.trim())
  );
}

export function parseCrossSnapshot(raw: unknown): CrossSnapshot {
  const record = rec(raw);
  const quotes = new Map<AssetId, CrossQuote>();
  const asOfUtcMs = timestamp(record.asOfUtcMs);
  const generation = txt(record.generation);
  if ((asOfUtcMs === null) !== !generation || !Array.isArray(record.quotes) || !Array.isArray(record.predictions)) {
    throw new Error('跨资产行情响应不完整');
  }
  for (const v of record.quotes.slice(0, 15)) {
    const q = rec(v);
    const id = txt(q.id) as AssetId;
    if (!knownAssets.has(id) || quotes.has(id)) continue;
    const kind = txt(q.kind);
    const contract = txt(q.contract);
    const usYield = id === 'US10Y' && (kind === 'NOMINAL_YIELD' || kind === 'MACRO_CACHE');
    const rawChangeUnit = txt(q.changeUnit).toLowerCase();
    const rawUnit = txt(q.unit);
    // Never display a percentage price as a yield or compare a futures move in yield bp.
    const changeUnit = usYield ? (['bps', 'bp'].includes(rawChangeUnit) ? 'bp' : '')
      : (['%', 'pct', 'percent'].includes(rawChangeUnit) ? '%' : '');
    const unit = usYield ? (['%', 'pct', 'percent'].includes(rawUnit.toLowerCase()) ? '%' : '') : rawUnit === '%' ? '' : rawUnit;
    const time = timestamp(q.quoteTimeUtcMs);
    const received = timestamp(q.receivedAtUtcMs);
    const available = timestamp(q.availableAtUtcMs);
    let state = quoteState(q.state);
    const inconsistentTime = asOfUtcMs === null || (time !== null && time > asOfUtcMs) || (received !== null && received > asOfUtcMs)
      || (available !== null && available > asOfUtcMs)
      || (time !== null && received !== null && time > received)
      || (received !== null && available !== null && received > available);
    const value = !inconsistentTime && (!usYield || unit) ? num(q.value) : null;
    if (inconsistentTime || (state === 'LIVE' && (!time || !received || !available || value === null))) state = 'UNKNOWN';
    const windows: CrossQuote['windows'] = {};
    for (const w of ['5', '15', '60'] as const) {
      const slot = rec(rec(q.windows)[w]);
      if (Object.keys(slot).length > 0) windows[w] = {
        change: changeUnit && !inconsistentTime ? num(slot.change) : null,
        state: quoteState(slot.state),
      };
    }
    quotes.set(id, {
      id, state, kind, contract, unit, value, changeUnit,
      change: changeUnit && !inconsistentTime ? num(q.change) : null,
      name: txt(q.name), source: txt(q.source), reference: txt(q.reference),
      quoteTimeUtcMs: time, receivedAtUtcMs: received, availableAtUtcMs: available, windows,
    });
  }
  const predictions: CrossShadow[] = [];
  for (const h of crossHorizons) {
    const p = rec(record.predictions.find(v => rec(v).horizonMinutes === h));
    const issuedAtUtcMs = timestamp(p.issuedAtUtcMs);
    const maturityUtcMs = timestamp(p.maturityUtcMs);
    const timed = issuedAtUtcMs !== null && maturityUtcMs !== null
      && asOfUtcMs !== null && issuedAtUtcMs <= asOfUtcMs && maturityUtcMs - issuedAtUtcMs === h * 60000;
    const state = txt(p.state) || 'SHADOW_PENDING';
    const bias = txt(p.bias);
    const shadowReady = timed && state === 'SHADOW_READY' && asOfUtcMs! < maturityUtcMs!;
    const drivers = Array.isArray(p.drivers) ? p.drivers.slice(0, 6)
      .map(driver => typeof driver === 'string' ? txt(driver) : txt(rec(driver).detail || rec(driver).factor)).filter(Boolean) : [];
    predictions.push({
      horizonMinutes: h,
      state: state === 'SHADOW_READY' && !shadowReady ? 'INSUFFICIENT_DATA' : state,
      bias: shadowReady && ['BULLISH', 'BEARISH', 'NEUTRAL', 'UP', 'DOWN', 'FLAT'].includes(bias) ? bias : '',
      issuedAtUtcMs: timed ? issuedAtUtcMs : null, maturityUtcMs: timed ? maturityUtcMs : null,
      reason: txt(p.reason, 240), drivers: shadowReady ? drivers : [],
    });
  }
  return { asOfUtcMs, generation, quotes: [...quotes.values()], predictions, ingress: parseIngress(record.ingress) };
}

export async function getCrossSnapshot(signal: AbortSignal): Promise<CrossSnapshot> {
  return parseCrossSnapshot(await apiRequest<unknown>('/cross-assets/snapshot', 'GET', undefined, undefined, signal));
}
