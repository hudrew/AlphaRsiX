/**
 * Read-only helpers for extra volume tools. Legacy row.vol is range-adjusted
 * indicator activity; row.ofMode describes a different order-flow heuristic.
 * Neither can establish the origin or unit of a candle's volume.
 */
export type VolumeBasis = 'REAL_VOLUME' | 'TICK_PROXY';
export type VerifiedVolumeMode = 'VERIFIED_TRADE_VOLUME' | 'VERIFIED_QUOTE_COUNT';

export interface ChartVolumeBar {
  t: number;
  ct: number;
  o: number;
  h: number;
  l: number;
  c: number;
  closed?: boolean | null;
  volume?: number | null;
  volumeMode?: VerifiedVolumeMode | string | null;
  vol?: number | null;
  ofMode?: string | null;
  volRatio?: number | null;
}

export type VolumeToolReason =
  | 'INVALID_CUTOFF'
  | 'INVALID_ANCHOR'
  | 'ANCHOR_NOT_COVERED'
  | 'INVALID_RANGE'
  | 'TOO_MANY_CANDLES'
  | 'NO_CLOSED_BARS'
  | 'INVALID_CANDLE'
  | 'UNVERIFIED_CANDLE_CLOSE'
  | 'UNKNOWN_VOLUME_PROVENANCE'
  | 'MIXED_VOLUME_MODES'
  | 'VOLUME_MODE_MISMATCH'
  | 'INVALID_VOLUME'
  | 'ZERO_VOLUME'
  | 'INVALID_PRICE_RANGE'
  | 'INVALID_LOOKBACK'
  | 'INSUFFICIENT_BASELINE'
  | 'ZERO_BASELINE';

type Availability =
  | { status: 'READY'; reason: null }
  | { status: 'UNAVAILABLE'; reason: VolumeToolReason };

export type VwapAnchor = { kind: 'WEEKLY' | 'MONTHLY' | 'MANUAL'; utcMs?: number };
export interface VolumeRange { fromIndex: number; toIndexExclusive: number }
export interface VwapPoint { t: number; value: number }
export interface VolumeBin { low: number; high: number; volume: number }

export type AnchoredVwap = Availability & {
  basis: VolumeBasis;
  anchorUtcMs: number | null;
  points: VwapPoint[];
  usedBars: number;
  skippedPartialAnchor: boolean;
};

export type RangeVolumeProfile = Availability & {
  basis: VolumeBasis;
  bins: VolumeBin[];
  poc: number | null;
  val: number | null;
  vah: number | null;
  totalVolume: number | null;
  usedBars: number;
  valueAreaFraction: number;
};

export type ActivityRatio = Availability & {
  basis: VolumeBasis;
  ratio: number | null;
  referenceVolume: number | null;
  currentVolume: number | null;
  t: number | null;
  lookback: number;
};

const UTC_DAY_MS = 86_400_000;
const MAX_DATE_MS = 8_640_000_000_000_000;
const MAX_CANDLES = 60_000;
const MAX_PROFILE_CANDLES = 10_000;
const MAX_BINS = 96;
const VALUE_AREA_FRACTION = 0.70;
const READY = { status: 'READY', reason: null } as const;
type WeightedBar = ChartVolumeBar & { volume: number };

function unavailable(reason: VolumeToolReason) {
  return { status: 'UNAVAILABLE', reason } as const;
}

function utcMs(ms: unknown): ms is number {
  return typeof ms === 'number' && Number.isSafeInteger(ms) && ms >= 0 && ms <= MAX_DATE_MS;
}

/** Open time for each bar is also the chart coordinate for its close-only result. */
function validateTimeline(bars: readonly ChartVolumeBar[]): VolumeToolReason | null {
  let previousClose: number | undefined;
  for (const bar of bars) {
    if (!bar || !utcMs(bar.t) || !utcMs(bar.ct) || bar.ct <= bar.t ||
          (previousClose != null && bar.t < previousClose)) return 'INVALID_CANDLE';
    previousClose = bar.ct;
  }
  return null;
}

/**
 * A trailing, explicitly incomplete or future candle never contributes. An
 * incomplete interior candle followed by a completed one signals bad ordering.
 * Missing closed metadata on an otherwise elapsed candle is not inferred.
 */
function selectClosed(bars: readonly ChartVolumeBar[], now: number): ChartVolumeBar[] | VolumeToolReason {
  const closed: ChartVolumeBar[] = [];
  let pending = false;
  for (const bar of bars) {
    if (bar.ct > now || bar.closed === false) {
      pending = true;
      continue;
    }
    if (bar.closed !== true) return 'UNVERIFIED_CANDLE_CLOSE';
    if (pending) return 'INVALID_CANDLE';
    closed.push(bar);
  }
  return closed.length ? closed : 'NO_CLOSED_BARS';
}

function verifyWeight(
  bars: readonly ChartVolumeBar[], basis: VolumeBasis,
): readonly WeightedBar[] | VolumeToolReason {
  const wanted = basis === 'REAL_VOLUME' ? 'VERIFIED_TRADE_VOLUME'
    : basis === 'TICK_PROXY' ? 'VERIFIED_QUOTE_COUNT' : null;
  if (!wanted) return 'UNKNOWN_VOLUME_PROVENANCE';
  const modes = new Set<VerifiedVolumeMode>();
  for (const bar of bars) {
    const { o, h, l, c } = bar;
    if (![o, h, l, c].every(Number.isFinite) || h < l || o < l || o > h || c < l || c > h)
      return 'INVALID_CANDLE';
    const actual = bar.volumeMode;
    if (actual !== 'VERIFIED_TRADE_VOLUME' && actual !== 'VERIFIED_QUOTE_COUNT')
      return 'UNKNOWN_VOLUME_PROVENANCE';
    modes.add(actual);
    const weight = bar.volume;
    if (typeof weight !== 'number' || !Number.isFinite(weight) || weight < 0 ||
        (actual === 'VERIFIED_QUOTE_COUNT' && !Number.isSafeInteger(weight))) return 'INVALID_VOLUME';
  }
  if (modes.size > 1) return 'MIXED_VOLUME_MODES';
  if (!modes.has(wanted)) return 'VOLUME_MODE_MISMATCH';
  return bars as readonly WeightedBar[];
}

/** UTC boundaries, independent of browser time zone and DST. */
function automaticAnchor(kind: 'WEEKLY' | 'MONTHLY', reference: number): number {
  const date = new Date(reference);
  date.setUTCHours(0, 0, 0, 0);
  if (kind === 'MONTHLY') date.setUTCDate(1);
  else date.setTime(date.valueOf() - ((date.getUTCDay() + 6) % 7) * UTC_DAY_MS);
  return date.valueOf();
}

/**
 * Close-only HLC3 weighted average. Excludes candles straddling the anchor
 * rather than pretending their post-anchor volume is known. The anchor may
 * lie in a gap, but history must start no later than it; no preceding data
 * is fetched or synthesized. Periodic modes reference the last completed
 * bar in the loaded slice, including for historical replay.
 */
export function anchoredVwap(
  bars: readonly ChartVolumeBar[], anchor: VwapAnchor, nowUtcMs: number, basis: VolumeBasis,
): AnchoredVwap {
  let anchorUtcMs: number | null = null;
  let skippedPartialAnchor = false;
  const fail = (reason: VolumeToolReason): AnchoredVwap => ({
    ...unavailable(reason), basis, anchorUtcMs, points: [], usedBars: 0, skippedPartialAnchor,
  });
  if (!utcMs(nowUtcMs)) return fail('INVALID_CUTOFF');
  if (bars.length > MAX_CANDLES) return fail('TOO_MANY_CANDLES');
  if (anchor.kind === 'MANUAL') {
    if (!utcMs(anchor.utcMs) || anchor.utcMs > nowUtcMs) return fail('INVALID_ANCHOR');
    anchorUtcMs = anchor.utcMs;
  } else if (anchor.kind !== 'WEEKLY' && anchor.kind !== 'MONTHLY') {
    return fail('INVALID_ANCHOR');
  }
  const invalidTimeline = validateTimeline(bars);
  if (invalidTimeline) return fail(invalidTimeline);
  if (!bars.length) return fail('NO_CLOSED_BARS');
  if (anchorUtcMs == null) {
    // Include elapsed-but-unattested bars in deciding the period, so we do not
    // quietly roll back to an older week/month if the current period is missing proof.
    let i = bars.length - 1;
    while (i >= 0 && (bars[i]!.ct > nowUtcMs || bars[i]!.closed === false)) i--;
    const last = bars[i];
    if (!last) return fail('NO_CLOSED_BARS');
    anchorUtcMs = automaticAnchor(anchor.kind as 'WEEKLY' | 'MONTHLY', last.ct - 1);
    if (!utcMs(anchorUtcMs)) return fail('INVALID_ANCHOR');
  }
  if (bars[0]!.t > anchorUtcMs) return fail('ANCHOR_NOT_COVERED');
  skippedPartialAnchor = bars.some(bar => bar.t < anchorUtcMs! && bar.ct > anchorUtcMs!);
  const closed = selectClosed(bars.filter(bar => bar.t >= anchorUtcMs!), nowUtcMs);
  if (typeof closed === 'string') return fail(closed);
  const weighted = verifyWeight(closed, basis);
  if (typeof weighted === 'string') return fail(weighted);

  let sum = 0;
  let average = 0;
  const points: VwapPoint[] = [];
  for (const bar of weighted) {
    if (bar.volume > 0) {
      sum += bar.volume;
      if (!Number.isFinite(sum)) return fail('INVALID_VOLUME');
      const share = bar.volume / sum;
      const typical = bar.h / 3 + bar.l / 3 + bar.c / 3;
      average = average * (1 - share) + typical * share;
      if (!Number.isFinite(average)) return fail('INVALID_PRICE_RANGE');
    }
    if (sum > 0) points.push({ t: bar.t, value: average });
  }
  if (!points.length) return fail('ZERO_VOLUME');
  return { ...READY, basis, anchorUtcMs, points, usedBars: weighted.length, skippedPartialAnchor };
}

/**
 * OHLC approximation, never tick-by-price volume. Spreads each closed bar's
 * selected volume over its high-low interval uniformly. The value area starts
 * at the POC, expanding towards the higher-volume immediate neighbor until
 * reaching 70% of weight. Ties consistently choose the lower price.
 */
export function rangeVolumeProfile(
  bars: readonly ChartVolumeBar[], range: VolumeRange, nowUtcMs: number,
  basis: VolumeBasis, binCount = 24,
): RangeVolumeProfile {
  const fail = (reason: VolumeToolReason): RangeVolumeProfile => ({
    ...unavailable(reason), basis, bins: [], poc: null, val: null, vah: null,
    totalVolume: null, usedBars: 0, valueAreaFraction: VALUE_AREA_FRACTION,
  });
  if (!utcMs(nowUtcMs)) return fail('INVALID_CUTOFF');
  const { fromIndex, toIndexExclusive } = range;
  if (!Number.isSafeInteger(fromIndex) || !Number.isSafeInteger(toIndexExclusive) ||
      fromIndex < 0 || toIndexExclusive <= fromIndex || toIndexExclusive > bars.length ||
      !Number.isSafeInteger(binCount) || binCount < 1 || binCount > MAX_BINS) return fail('INVALID_RANGE');
  if (toIndexExclusive - fromIndex > MAX_PROFILE_CANDLES) return fail('TOO_MANY_CANDLES');
  const selected = bars.slice(fromIndex, toIndexExclusive);
  const invalidTimeline = validateTimeline(selected);
  if (invalidTimeline) return fail(invalidTimeline);
  const closed = selectClosed(selected, nowUtcMs);
  if (typeof closed === 'string') return fail(closed);
  const weighted = verifyWeight(closed, basis);
  if (typeof weighted === 'string') return fail(weighted);

  let low = Infinity;
  let high = -Infinity;
  let total = 0;
  for (const bar of weighted) {
    if (bar.volume === 0) continue;
    low = Math.min(low, bar.l);
    high = Math.max(high, bar.h);
    total += bar.volume;
  }
  if (!Number.isFinite(total)) return fail('INVALID_VOLUME');
  if (total <= 0) return fail('ZERO_VOLUME');
  if (high === low) {
    return { ...READY, basis, bins: [{ low, high, volume: total }], poc: low, val: low, vah: high,
      totalVolume: total, usedBars: weighted.length, valueAreaFraction: VALUE_AREA_FRACTION };
  }
  const span = high - low;
  const step = span / binCount;
  if (!Number.isFinite(step) || step <= 0) return fail('INVALID_PRICE_RANGE');
  const bins: VolumeBin[] = Array.from({ length: binCount }, (_, i) => ({
    low: low + step * i,
    high: i === binCount - 1 ? high : low + step * (i + 1),
    volume: 0,
  }));
  if (bins.some(bin => !Number.isFinite(bin.low) || !Number.isFinite(bin.high) || bin.high <= bin.low))
    return fail('INVALID_PRICE_RANGE');

  for (const bar of weighted) {
    if (bar.volume === 0) continue;
    if (bar.h === bar.l) {
      // Bins are [low, high), with the last bin also owning its upper boundary.
      const found = bins.findIndex(bin => bar.l < bin.high);
      bins[found === -1 ? bins.length - 1 : found]!.volume += bar.volume;
      continue;
    }
    const candleSpan = bar.h - bar.l;
    if (!Number.isFinite(candleSpan) || candleSpan <= 0) return fail('INVALID_PRICE_RANGE');
    let remaining = bar.volume;
    let lastTouched = -1;
    for (let i = 0; i < bins.length; i++) {
      const bin = bins[i]!;
      const overlap = Math.min(bin.high, bar.h) - Math.max(bin.low, bar.l);
      if (overlap <= 0) continue;
      lastTouched = i;
      const share = Math.min(remaining, bar.volume * (overlap / candleSpan));
      bin.volume += share;
      remaining -= share;
    }
    if (lastTouched < 0) return fail('INVALID_PRICE_RANGE');
    bins[lastTouched]!.volume += remaining; // Retain weight lost to floating-point division.
  }

  let peak = 0;
  for (let i = 1; i < bins.length; i++) if (bins[i]!.volume > bins[peak]!.volume) peak = i;
  let left = peak;
  let right = peak;
  let inArea = bins[peak]!.volume;
  while (inArea < total * VALUE_AREA_FRACTION && (left > 0 || right < bins.length - 1)) {
    const lowNeighbor = left > 0 ? bins[left - 1]!.volume : -1;
    const highNeighbor = right < bins.length - 1 ? bins[right + 1]!.volume : -1;
    if (lowNeighbor >= highNeighbor) inArea += bins[--left]!.volume;
    else inArea += bins[++right]!.volume;
  }
  const center = bins[peak]!.low + (bins[peak]!.high - bins[peak]!.low) / 2;
  return { ...READY, basis, bins, poc: center, val: bins[left]!.low, vah: bins[right]!.high,
    totalVolume: total, usedBars: weighted.length, valueAreaFraction: VALUE_AREA_FRACTION };
}

/** Last closed candle divided by the median weight of its preceding candles. No actor/direction inference. */
export function activityRatio(
  bars: readonly ChartVolumeBar[], nowUtcMs: number, basis: VolumeBasis, lookback = 20,
): ActivityRatio {
  const fail = (reason: VolumeToolReason): ActivityRatio => ({
    ...unavailable(reason), basis, ratio: null, referenceVolume: null, currentVolume: null, t: null, lookback,
  });
  if (!utcMs(nowUtcMs)) return fail('INVALID_CUTOFF');
  if (!Number.isSafeInteger(lookback) || lookback < 3 || lookback > 100) return fail('INVALID_LOOKBACK');
  if (bars.length > MAX_CANDLES) return fail('TOO_MANY_CANDLES');
  const invalidTimeline = validateTimeline(bars);
  if (invalidTimeline) return fail(invalidTimeline);
  // Verify close metadata only in the latest relevant window. History outside
  // the ratio must not accidentally affect this separately scoped tool.
  let last = bars.length - 1;
  while (last >= 0 && (bars[last]!.ct > nowUtcMs || bars[last]!.closed === false)) last--;
  if (last < 0) return fail('NO_CLOSED_BARS');
  if (last < lookback) return fail('INSUFFICIENT_BASELINE');
  const closed = selectClosed(bars.slice(last - lookback, last + 1), nowUtcMs);
  if (typeof closed === 'string') return fail(closed);
  if (closed.length !== lookback + 1) return fail('INSUFFICIENT_BASELINE');
  const verified = verifyWeight(closed, basis);
  if (typeof verified === 'string') return fail(verified);

  const baseline = verified.slice(0, lookback).map(b => b.volume).sort((a, b) => a - b);
  const mid = Math.floor(lookback / 2);
  const referenceVolume = lookback % 2 ? baseline[mid]! : baseline[mid - 1]! / 2 + baseline[mid]! / 2;
  if (referenceVolume <= 0) return fail('ZERO_BASELINE');
  const current = verified[verified.length - 1]!;
  const ratio = current.volume / referenceVolume;
  if (!Number.isFinite(ratio)) return fail('INVALID_VOLUME');
  return { ...READY, basis, ratio, referenceVolume, currentVolume: current.volume, t: current.t, lookback };
}
