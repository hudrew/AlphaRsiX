/**
 * Point-in-time diagnostic only. The caller must supply the expected identity from independently
 * trusted authorization/context, never by copying it from the snapshot being evaluated.
 * No market-data request, order logic, candle fallback, or research/promotion decision.
 */
export interface NativeQuoteExpectation {
  symbol: string;
  sourceId: string;
  contract: string;
  generation: string;
}
export interface NativeQuotePoint {
  sequence: number;
  observedAtUtcMs: number;
  availableAtUtcMs: number;
  bid: number;
  ask: number;
}
export interface NativeQuoteSnapshot extends NativeQuoteExpectation {
  schema: 'alpharsix.native-quotes.v1';
  provenance: 'BROKER_NATIVE';
  authorization: 'APPROVED';
  quotes: readonly NativeQuotePoint[];
}
export interface NativeQuoteLimits {
  maxQuoteAgeMs: number;
  maxGapMs: number;
  maxAvailabilityLagMs: number;
  maxRows: number;
}
export interface NativeQuoteDiagnostics {
  status: 'READY' | 'UNAVAILABLE' | 'STALE' | 'INVALID' | 'INSUFFICIENT_HISTORY';
  reason: 'OK' | 'NO_AUTHORIZED_SOURCE' | 'NO_SNAPSHOT' | 'UNTRUSTED_SNAPSHOT'
    | 'IDENTITY_MISMATCH' | 'INVALID_LIMITS' | 'INVALID_QUOTE' | 'OUT_OF_ORDER'
    | 'QUOTE_GAP' | 'QUOTE_STALE' | 'WINDOW_NOT_READY';
  /** Ask minus bid in quote price units, not a pip count. */
  spread: number | null;
  /** Net observed mid-price displacement, not max/min range or a tradeable return. */
  delta5s: number | null;
  delta10s: number | null;
  observedAtUtcMs: number | null;
  availableAtUtcMs: number | null;
  sourceId: string | null;
}
const defaults: NativeQuoteLimits = {
  maxQuoteAgeMs: 2_000,
  maxGapMs: 2_000,
  maxAvailabilityLagMs: 2_000,
  maxRows: 4096
};
const identityKeys = ['symbol', 'sourceId', 'contract', 'generation'] as const;
const snapshotKeys = ['schema', 'provenance', 'authorization', 'quotes', ...identityKeys];
const pointKeys = ['sequence', 'observedAtUtcMs', 'availableAtUtcMs', 'bid', 'ask'];
const identifier = /^[A-Za-z0-9][A-Za-z0-9._:/-]{0,95}$/;

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}
function exactKeys(value: Record<string, unknown>, keys: readonly string[]) {
  return Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key));
}
function int(value: unknown, min: number, max = Number.MAX_SAFE_INTEGER): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= min && value <= max;
}
function price(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value) && value > 0 && value <= 1e12;
}
function midpoint(q: NativeQuotePoint) {
  return q.bid + (q.ask - q.bid) / 2;
}
function empty(
  status: NativeQuoteDiagnostics['status'],
  reason: NativeQuoteDiagnostics['reason']
): NativeQuoteDiagnostics {
  return { status, reason, spread: null, delta5s: null, delta10s: null,
    observedAtUtcMs: null, availableAtUtcMs: null, sourceId: null };
}

/** Use a snapshot of one explicitly approved broker contract/generation, or remain unavailable. */
export function evaluateNativeQuoteDiagnostics(
  snapshot: unknown,
  expected: NativeQuoteExpectation | null,
  nowUtcMs: number,
  limits?: Partial<NativeQuoteLimits>
): NativeQuoteDiagnostics {
  if (!expected || !identityKeys.every(k =>
    typeof expected[k] === 'string' && identifier.test(expected[k]))) {
    return empty('UNAVAILABLE', 'NO_AUTHORIZED_SOURCE');
  }
  if (snapshot == null) return empty('UNAVAILABLE', 'NO_SNAPSHOT');

  const cfg = { ...defaults, ...limits };
  if (!int(nowUtcMs, 1)
    || !int(cfg.maxRows, 1, 16_384)
    || !int(cfg.maxQuoteAgeMs, 1, 60_000)
    || !int(cfg.maxGapMs, 1, 5_000)
    || !int(cfg.maxAvailabilityLagMs, 0, 5_000)) return empty('INVALID', 'INVALID_LIMITS');

  if (!record(snapshot) || !exactKeys(snapshot, snapshotKeys)
    || snapshot.schema !== 'alpharsix.native-quotes.v1'
    || snapshot.provenance !== 'BROKER_NATIVE'
    || snapshot.authorization !== 'APPROVED') return empty('INVALID', 'UNTRUSTED_SNAPSHOT');

  if (!identityKeys.every(k => snapshot[k] === expected[k])) {
    return empty('INVALID', 'IDENTITY_MISMATCH');
  }

  if (!Array.isArray(snapshot.quotes) || snapshot.quotes.length > cfg.maxRows) {
    return empty('INVALID', 'INVALID_QUOTE');
  }
  if (!snapshot.quotes.length) return empty('UNAVAILABLE', 'NO_SNAPSHOT');

  const quotes: NativeQuotePoint[] = [];
  let prior: NativeQuotePoint | undefined;
  for (const value of snapshot.quotes as unknown[]) {
    if (!record(value) || !exactKeys(value, pointKeys)) return empty('INVALID', 'INVALID_QUOTE');
    const { sequence, observedAtUtcMs, availableAtUtcMs, bid, ask } = value;
    if (!int(sequence, 1) || !int(observedAtUtcMs, 1, nowUtcMs)
      || !int(availableAtUtcMs, observedAtUtcMs, nowUtcMs)
      || !price(bid) || !price(ask) || bid > ask) return empty('INVALID', 'INVALID_QUOTE');
    if (availableAtUtcMs - observedAtUtcMs > cfg.maxAvailabilityLagMs) {
      return empty('STALE', 'QUOTE_STALE');
    }
    // Native streams can carry more than one quote in a single millisecond. Sequence provides
    // the exact order for those ties. Do not reorder, forward-fill, or bridge a sequence hole.
    if (prior && (sequence <= prior.sequence || observedAtUtcMs < prior.observedAtUtcMs
      || availableAtUtcMs < prior.availableAtUtcMs)) return empty('INVALID', 'OUT_OF_ORDER');
    if (prior && (sequence !== prior.sequence + 1
      || observedAtUtcMs - prior.observedAtUtcMs > cfg.maxGapMs
      || availableAtUtcMs - prior.availableAtUtcMs > cfg.maxGapMs)) return empty('INVALID', 'QUOTE_GAP');

    prior = { sequence, observedAtUtcMs, availableAtUtcMs, bid, ask };
    quotes.push(prior);
  }

  const latest = quotes[quotes.length - 1];
  if (nowUtcMs - latest.observedAtUtcMs > cfg.maxQuoteAgeMs) return empty('STALE', 'QUOTE_STALE');

  const at = (duration: number): number | null => {
    const cutoff = latest.observedAtUtcMs - duration;
    for (let i = quotes.length - 2; i >= 0; i--) {
      const q = quotes[i];
      // Both observed and available by the historic cutoff. With equal-millisecond timestamps
      // this selects the newest valid sequence; delayed values cannot repair missing history.
      if (q.availableAtUtcMs > cutoff) continue;
      if (cutoff - q.observedAtUtcMs > cfg.maxGapMs) return null;
      return midpoint(latest) - midpoint(q);
    }
    return null;
  };
  const delta5s = at(5_000);
  const delta10s = at(10_000);
  const complete = delta5s !== null && delta10s !== null;
  return {
    status: complete ? 'READY' : 'INSUFFICIENT_HISTORY',
    reason: complete ? 'OK' : 'WINDOW_NOT_READY',
    spread: latest.ask - latest.bid,
    delta5s,
    delta10s,
    observedAtUtcMs: latest.observedAtUtcMs,
    availableAtUtcMs: latest.availableAtUtcMs,
    sourceId: expected.sourceId
  };
}
