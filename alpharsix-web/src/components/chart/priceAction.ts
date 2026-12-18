/** Closed-bar price-action annotations for inspection only. No signal, entry, or order API. */
export interface PriceActionBar {
  /** Open and close times in Unix milliseconds, ordered oldest first. */
  t: number;
  ct: number;
  closed?: boolean | null;
  o: number;
  h: number;
  l: number;
  c: number;
  rsi?: number | null;
  macdHist?: number | null;
  /** An explicitly relative (not absolute) volume dimension; never inferred. */
  volRatio?: number | null;
}
export type PriceActionCategory = 'candles' | 'structure' | 'breakout' | 'divergence';
export type PriceActionKind = 'PIN_BAR' | 'HARAMI' | 'INSIDE_BAR' | 'ENGULFING' | 'STRUCTURE_BREAK'
  | 'SWEEP_RECLAIM' | 'BREAKOUT_RETEST' | 'RSI_DIVERGENCE' | 'MACD_DIVERGENCE' | 'VOLUME_PROXY_DIVERGENCE';
export type PriceActionDirection = 'BULLISH' | 'BEARISH' | 'NEUTRAL';
export interface PriceActionMark {
  kind: PriceActionKind;
  direction: PriceActionDirection;
  /** Timestamp of the visible candle's open, never the historical swing being compared. */
  timeUtcMs: number;
  /** Earliest confirming close; no historical repainting to the pivot. */
  availableAtUtcMs: number;
  price: number;
  referencePrice?: number;
  /** Research details; polarity and dimensions do not indicate executed orders. */
  evidence?: {
    olderPivotTimeUtcMs: number;
    recentPivotTimeUtcMs: number;
    olderIndicator: number;
    recentIndicator: number;
  };
}
export interface PriceActionOptions {
  /** Caller-owned verified snapshot cutoff, not the browser clock. */
  asOfUtcMs: number;
  categories?: readonly PriceActionCategory[];
  /** Optional maximum inter-candle gap. Breaking this boundary clears all context. */
  maxGapMs?: number;
  /** Explicit opt-in. Relative volume is a proxy, not exchange volume or a vendor formula. */
  includeVolumeProxy?: boolean;
}

const timestamp = (n: number) => Number.isSafeInteger(n) && n > 0;
const numeric = (n: unknown): n is number => typeof n === 'number' && Number.isFinite(n) && Math.abs(n) < 1e12;
function valid(b: PriceActionBar): boolean {
  return !!b && b.closed !== false && timestamp(b.t) && timestamp(b.ct) && b.ct > b.t
    && [b.o, b.h, b.l, b.c].every(numeric) && b.l <= Math.min(b.o,b.c) && b.h >= Math.max(b.o,b.c);
}
const top = (b: PriceActionBar) => Math.max(b.o,b.c);
const bottom = (b: PriceActionBar) => Math.min(b.o,b.c);
const body = (b: PriceActionBar) => Math.abs(b.o-b.c);
const sign = (b: PriceActionBar) => Math.sign(b.c-b.o);
const SWING = 2;
const RETEST_WINDOW = 8;

type Pivot = { bar: PriceActionBar; atIndex: number; price: number };
type Break = { pivot: Pivot; brokeAt: number };
const strength = [
  { kind: 'RSI_DIVERGENCE', value: (b: PriceActionBar) => numeric(b.rsi) && b.rsi >= 0 && b.rsi <= 100 ? b.rsi : null },
  { kind: 'MACD_DIVERGENCE', value: (b: PriceActionBar) => numeric(b.macdHist) ? b.macdHist : null },
  { kind: 'VOLUME_PROXY_DIVERGENCE', value: (b: PriceActionBar) => numeric(b.volRatio) && b.volRatio > 0 ? b.volRatio : null },
] as const;

export function analyzePriceAction(bars: readonly PriceActionBar[], options: PriceActionOptions): PriceActionMark[] {
  if (!timestamp(options.asOfUtcMs)) return [];
  const wanted = new Set(options.categories ?? ['candles', 'structure', 'breakout', 'divergence']);
  const ahead = options.maxGapMs;
  if (ahead != null && (!Number.isFinite(ahead) || ahead <= 0)) return [];
  const out: PriceActionMark[] = [];
  let segment: PriceActionBar[] = [];
  let high: Pivot | undefined, low: Pivot | undefined, up: Break | undefined, down: Break | undefined;
  let consumedHigh: Pivot | undefined, consumedLow: Pivot | undefined;
  let lastOpen = 0, lastClose = 0;
  const reset = () => { segment = []; high = low = consumedHigh = consumedLow = undefined; up = down = undefined; };
  for (const b of bars) {
    if (!valid(b) || b.t <= lastOpen || b.t < lastClose) { reset(); continue; }
    lastOpen = b.t;
    lastClose = b.ct;
    // Stop at cutoff: ordered later rows cannot certify any earlier pattern.
    if (b.ct > options.asOfUtcMs) break;
    const previousSegment = segment.at(-1);
    if (previousSegment && ahead != null && b.t - previousSegment.ct > ahead) reset();
    const p = segment.at(-1);
    segment.push(b);
    const atIndex = segment.length - 1;
    const mark = (kind: PriceActionKind, direction: PriceActionDirection, price: number, referencePrice?: number,
      evidence?: PriceActionMark['evidence']) => out.push({
        kind, direction, price, timeUtcMs: b.t, availableAtUtcMs: b.ct,
        ...(referencePrice == null ? {} : { referencePrice }), ...(evidence == null ? {} : { evidence }),
      });
    if (wanted.has('candles')) {
      const range = b.h - b.l, size = body(b);
      const topWick = b.h - top(b), bottomWick = bottom(b) - b.l;
      if (range > 0 && size <= range * .33) {
        if (bottomWick >= range * .60 && topWick <= range * .20 && b.c >= b.l + range * .66)
          mark('PIN_BAR', 'BULLISH', b.l);
        else if (topWick >= range * .60 && bottomWick <= range * .20 && b.c <= b.l + range * .34)
          mark('PIN_BAR', 'BEARISH', b.h);
      }
      if (p) {
        const color = sign(b), previousColor = sign(p);
        if (b.h < p.h && b.l > p.l) mark('INSIDE_BAR', 'NEUTRAL', b.c, p.c);
        if (color && previousColor === -color) {
          const direction = color > 0 ? 'BULLISH' : 'BEARISH';
          if (top(b) < top(p) && bottom(b) > bottom(p) && body(b) <= body(p) * .6)
            mark('HARAMI', direction, b.c, p.c);
          if (top(b) >= top(p) && bottom(b) <= bottom(p) && body(b) > body(p))
            mark('ENGULFING', direction, b.c, p.c);
        }
      }
    }
    // Replay previously known breakout states first; the breaking candle cannot retest itself.
    if (up) {
      if (atIndex - up.brokeAt > RETEST_WINDOW || b.c < up.pivot.price) up = undefined;
      else if (b.l <= up.pivot.price && b.c > up.pivot.price) {
        if (wanted.has('breakout')) mark('BREAKOUT_RETEST', 'BULLISH', b.c, up.pivot.price);
        up = undefined;
      }
    }
    if (down) {
      if (atIndex - down.brokeAt > RETEST_WINDOW || b.c > down.pivot.price) down = undefined;
      else if (b.h >= down.pivot.price && b.c < down.pivot.price) {
        if (wanted.has('breakout')) mark('BREAKOUT_RETEST', 'BEARISH', b.c, down.pivot.price);
        down = undefined;
      }
    }
    if (p) {
      const above = high && b.c > high.price && p.c <= high.price && high !== consumedHigh;
      const below = low && b.c < low.price && p.c >= low.price && low !== consumedLow;
      if (above && high) {
        if (wanted.has('structure')) mark('STRUCTURE_BREAK', 'BULLISH', b.c, high.price);
        up = { pivot: high, brokeAt: atIndex };
        consumedHigh = high;
        down = undefined;
      } else if (below && low) {
        if (wanted.has('structure')) mark('STRUCTURE_BREAK', 'BEARISH', b.c, low.price);
        down = { pivot: low, brokeAt: atIndex };
        consumedLow = low;
        up = undefined;
      } else if (wanted.has('structure')) {
        const sweepHigh = high && high !== consumedHigh && p.c <= high.price && b.h > high.price && b.c < high.price;
        const sweepLow = low && low !== consumedLow && p.c >= low.price && b.l < low.price && b.c > low.price;
        // A two-sided outside bar has no unique reclaim direction.
        if (sweepHigh && !sweepLow && high) mark('SWEEP_RECLAIM', 'BEARISH', b.h, high.price);
        if (sweepLow && !sweepHigh && low) mark('SWEEP_RECLAIM', 'BULLISH', b.l, low.price);
      }
    }

    if (atIndex >= SWING * 2) {
      const about = atIndex - SWING;
      const pivot = segment[about];
      const adjacent = segment.slice(about - SWING, atIndex + 1).filter((_, j) => j !== SWING);
      const isHigh = adjacent.every(x => x.h < pivot.h);
      const isLow = adjacent.every(x => x.l > pivot.l);
      const compare = (prior: Pivot | undefined, price: number, direction: PriceActionDirection) => {
        if (!wanted.has('divergence') || !prior) return;
        if (direction === 'BULLISH' ? price >= prior.price : price <= prior.price) return;
        for (const dimension of strength) {
          if (dimension.kind === 'VOLUME_PROXY_DIVERGENCE' && !options.includeVolumeProxy) continue;
          const a = dimension.value(prior.bar), z = dimension.value(pivot);
          if (a == null || z == null || (direction === 'BULLISH' ? z <= a : z >= a)) continue;
          mark(dimension.kind, direction, price, prior.price, {
            olderPivotTimeUtcMs: prior.bar.t, recentPivotTimeUtcMs: pivot.t, olderIndicator: a, recentIndicator: z,
          });
        }
      };
      // Confirm on this close; the current bar could not break a just-confirmed level earlier.
      if (isHigh && !isLow) { compare(high, pivot.h, 'BEARISH'); high = { bar: pivot, atIndex: about, price: pivot.h }; }
      if (isLow && !isHigh) { compare(low, pivot.l, 'BULLISH'); low = { bar: pivot, atIndex: about, price: pivot.l }; }
    }
  }
  return out;
}
