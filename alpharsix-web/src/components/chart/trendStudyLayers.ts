/** Causal annotations only; not an entry, exit, or order recommendation. */
export interface TrendStudyBar {
  t: number; ct: number; o: number; h: number; l: number; c: number;
}
export interface TrendStudyPoint {
  t: number;
  supertrend: number | null;
  supertrendDirection: 'UP' | 'DOWN' | null;
  keltnerMid: number | null;
  keltnerUpper: number | null;
  keltnerLower: number | null;
}
export const TREND_STUDY_CONFIG = {
  supertrend: { atrPeriod: 10, multiplier: 3, initialDirection: 'DOWN' },
  keltner: { emaPeriod: 20, atrPeriod: 20, multiplier: 2, price: 'close' },
  atr: 'Wilder, initial SMA of true ranges',
  ema: 'initial SMA of closes',
} as const;

const timestamp = (n: number) => Number.isSafeInteger(n) && n > 0;
const number = (n: number) => Number.isFinite(n) && Math.abs(n) < 1e12;
function smoother(period: number, alpha: number) {
  let count = 0, sum = 0, previous: number | null = null;
  return (x: number) => {
    if (previous == null) {
      sum += x;
      if (++count === period) previous = sum / period;
    } else {
      previous += alpha * (x - previous);
    }
    return previous;
  };
}
const { supertrend: st, keltner: kc } = TREND_STUDY_CONFIG;

export function trendStudyLayers(bars: readonly TrendStudyBar[], asOfUtcMs: number, maxGapMs?: number): TrendStudyPoint[] {
  let old: TrendStudyBar | undefined;
  let lastOpen = 0, lastClose = 0;
  let stAtr: ReturnType<typeof smoother>, kcAtr: ReturnType<typeof smoother>, center: ReturnType<typeof smoother>;
  let upper: number, lower: number, direction: 'UP' | 'DOWN' | null;
  function reset() {
    old = undefined;
    stAtr = smoother(st.atrPeriod, 1 / st.atrPeriod);
    kcAtr = smoother(kc.atrPeriod, 1 / kc.atrPeriod);
    center = smoother(kc.emaPeriod, 2 / (kc.emaPeriod + 1));
    upper = lower = 0;
    direction = null;
  }
  reset();
  const permitted = timestamp(asOfUtcMs)
    && (maxGapMs == null || (Number.isFinite(maxGapMs) && maxGapMs > 0));
  return bars.map(b => {
    const point: TrendStudyPoint = { t: b.t, supertrend: null, supertrendDirection: null,
      keltnerMid: null, keltnerUpper: null, keltnerLower: null };
    if (!permitted || !timestamp(b.t) || !timestamp(b.ct) || b.t >= b.ct
        || b.t <= lastOpen || b.t < lastClose) { reset(); return point; }
    lastOpen = b.t;
    lastClose = b.ct;
    if (b.ct > asOfUtcMs || ![b.o,b.h,b.l,b.c].every(number) || b.l > Math.min(b.o,b.c)
        || b.h < Math.max(b.o,b.c)) { reset(); return point; }
    if (old && maxGapMs != null && b.t - old.ct > maxGapMs) reset();
    const tr = old ? Math.max(b.h-b.l, Math.abs(b.h-old.c), Math.abs(b.l-old.c)) : b.h-b.l;
    const a = stAtr!(tr), wide = kcAtr!(tr), mid = center!(b.c);
    if (a != null) {
      const centerPrice = b.l + (b.h-b.l) / 2;
      const upperBasic = centerPrice + st.multiplier * a;
      const lowerBasic = centerPrice - st.multiplier * a;
      if (direction! == null) {
        upper = upperBasic;
        lower = lowerBasic;
        direction = st.initialDirection;
      } else {
        if (upperBasic < upper! || old!.c > upper!) upper = upperBasic;
        if (lowerBasic > lower! || old!.c < lower!) lower = lowerBasic;
        if (direction === 'DOWN' && b.c > upper!) direction = 'UP';
        else if (direction === 'UP' && b.c < lower!) direction = 'DOWN';
      }
      point.supertrendDirection = direction;
      point.supertrend = direction === 'UP' ? lower! : upper!;
    }
    if (wide != null && mid != null) {
      point.keltnerMid = mid;
      point.keltnerUpper = mid + kc.multiplier * wide;
      point.keltnerLower = mid - kc.multiplier * wide;
    }
    old = b;
    return point;
  });
}
