interface CandleTime {
  t: number;
  ct: number;
}

/** An assessment may annotate only an already closed candle in the visible slice. */
export function assessmentMarkerAnchor(bars: readonly CandleTime[], stamp: unknown): number {
  if (typeof stamp !== 'number' || !Number.isFinite(stamp)) return -1;
  let lo = 0;
  let hi = bars.length;
  while (lo < hi) {
    const middle = (lo + hi) >>> 1;
    if (bars[middle]!.ct <= stamp) lo = middle + 1;
    else hi = middle;
  }
  const candidate = bars[lo - 1];
  if (!candidate || !Number.isFinite(candidate.t) || !Number.isFinite(candidate.ct)) return -1;
  const width = candidate.ct - candidate.t;
  if (width <= 0 || stamp - candidate.ct >= width) return -1;
  return lo - 1;
}
