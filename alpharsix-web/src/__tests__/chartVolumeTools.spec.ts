import { describe, expect, it } from 'vitest';
import {
  activityRatio, anchoredVwap, rangeVolumeProfile,
  type ChartVolumeBar, type VerifiedVolumeMode,
} from '../utils/chartVolumeTools';

const WEEK = Date.parse('2026-12-14T00:00:00Z'); // Monday
const HOUR = 3_600_000;
const DAY = 24 * HOUR;
const mode: VerifiedVolumeMode = 'VERIFIED_TRADE_VOLUME';

function flat(t: number, p: number, volume: number, opts: Partial<ChartVolumeBar> = {}): ChartVolumeBar {
  return { t, ct: t + HOUR, o: p, h: p, l: p, c: p, volume, volumeMode: mode, closed: true, ...opts };
}

function series(values: number[], overrides: Partial<ChartVolumeBar> = {}) {
  return values.map((v, i) => flat(WEEK + i * HOUR, 100 + i, v, overrides));
}

describe('anchored VWAP', () => {
  it('anchors the latest loaded UTC week and ignores the crossing/unfinished candles', () => {
    const bars = [
      flat(WEEK - HOUR / 2, 900, 100),
      flat(WEEK + HOUR / 2, 10, 2),
      flat(WEEK + 1.5 * HOUR, 14, 6),
      flat(WEEK + 2.5 * HOUR, 999, 90, { closed: false }),
    ];
    const result = anchoredVwap(bars, { kind: 'WEEKLY' }, WEEK + 3 * HOUR, 'REAL_VOLUME');
    expect(result.status).toBe('READY');
    expect(result.anchorUtcMs).toBe(WEEK);
    expect(result.skippedPartialAnchor).toBe(true);
    expect(result.points.map(point => point.t)).toEqual([bars[1]!.t, bars[2]!.t]);
    expect(result.points[0]!.value).toBeCloseTo(10);
    expect(result.points[1]!.value).toBeCloseTo(13);
  });

  it('computes historical UTC month boundaries and refuses a truncated prefix', () => {
    const month = Date.parse('2026-12-01T00:00:00Z');
    const complete = [flat(month - HOUR, 999, 100), flat(month, 11, 1), flat(month + HOUR, 13, 1)];
    const asOf = WEEK + DAY;
    const result = anchoredVwap(complete, { kind: 'MONTHLY' }, asOf, 'REAL_VOLUME');
    expect(result.anchorUtcMs).toBe(month);
    expect(result.points[1]!.value).toBeCloseTo(12);
    const uncovered = anchoredVwap(complete.slice(2), { kind: 'MONTHLY' }, asOf, 'REAL_VOLUME');
    expect(uncovered.reason).toBe('ANCHOR_NOT_COVERED');
    expect(uncovered.points).toEqual([]);
  });

  it('skips a manual partial candle without using its volume, and includes an exact close boundary', () => {
    const bars = [
      flat(WEEK, 500, -100, { volumeMode: undefined }),
      flat(WEEK + HOUR, 10, 1, { l: 8, h: 15, c: 13 }),
      flat(WEEK + 2 * HOUR, 200, 1000, { closed: true }),
    ];
    const result = anchoredVwap(bars, { kind: 'MANUAL', utcMs: WEEK + 5 }, WEEK + 2 * HOUR, 'REAL_VOLUME');
    expect(result.skippedPartialAnchor).toBe(true);
    expect(result.points).toHaveLength(1);
    expect(result.points[0]!.value).toBeCloseTo(12);
    expect(anchoredVwap(bars, { kind: 'MANUAL', utcMs: WEEK + 4 * HOUR }, WEEK, 'REAL_VOLUME').reason)
      .toBe('INVALID_ANCHOR');
  });

  it('waits for positive cumulative volume rather than substituting close or emitting NaN', () => {
    const bars = series([0, 0, 8, 0]);
    const anchor = { kind: 'MANUAL', utcMs: WEEK } as const;
    const result = anchoredVwap(bars, anchor, WEEK + DAY, 'REAL_VOLUME');
    expect(result.points.map(point => point.t)).toEqual([bars[2]!.t, bars[3]!.t]);
    expect(result.points.map(point => point.value)).toEqual([102, 102]);
    expect(anchoredVwap(bars.slice(0, 2), anchor, WEEK + DAY, 'REAL_VOLUME').reason).toBe('ZERO_VOLUME');
  });
});

describe('range VPVR approximation', () => {
  it('uses only the half-open selection, conserves volume and makes lower ties deterministic', () => {
    const bars = [
      flat(WEEK, -1, -777, { volumeMode: undefined }),
      flat(WEEK + HOUR, 102, 40, { h: 104, l: 100 }),
      flat(WEEK + 2 * HOUR, 102, 30),
      flat(WEEK + 3 * HOUR, 999, -3, { closed: false }),
    ];
    const r = rangeVolumeProfile(bars, { fromIndex: 1, toIndexExclusive: 4 }, WEEK + 3.5 * HOUR, 'REAL_VOLUME', 4);
    expect(r.status).toBe('READY');
    expect(r.usedBars).toBe(2);
    expect(r.bins.map(b => b.volume)).toEqual([10, 10, 40, 10]);
    expect(r.totalVolume).toBe(70);
    expect(r.poc).toBe(102.5);
    expect(r.val).toBe(101);
    expect(r.vah).toBe(103);
    expect(r.valueAreaFraction).toBe(.70);
  });

  it('uses an exact equal-price bin for a flat range, never a fabricated spread', () => {
    const bars = [flat(WEEK, 3000, 7), flat(WEEK + HOUR, 3000, 2)];
    const r = rangeVolumeProfile(bars, { fromIndex: 0, toIndexExclusive: 2 }, WEEK + DAY, 'REAL_VOLUME', 12);
    expect(r.bins).toEqual([{ low: 3000, high: 3000, volume: 9 }]);
    expect([r.poc, r.val, r.vah]).toEqual([3000, 3000, 3000]);
  });

  it('rejects invalid selectors, invalid bounds, and arithmetic overflow without a partial profile', () => {
    const bars = series([Number.MAX_VALUE, Number.MAX_VALUE]);
    expect(rangeVolumeProfile(bars, { fromIndex: -1, toIndexExclusive: 1 }, WEEK + DAY, 'REAL_VOLUME').reason)
      .toBe('INVALID_RANGE');
    expect(rangeVolumeProfile(bars, { fromIndex: 0, toIndexExclusive: 2 }, WEEK + DAY, 'REAL_VOLUME', 5000).reason)
      .toBe('INVALID_RANGE');
    const overflow = rangeVolumeProfile(bars, { fromIndex: 0, toIndexExclusive: 2 }, WEEK + DAY, 'REAL_VOLUME');
    expect(overflow.reason).toBe('INVALID_VOLUME');
    expect(overflow.bins).toEqual([]);
    expect(rangeVolumeProfile([flat(WEEK, 2, 1, { h: 1 })], { fromIndex: 0, toIndexExclusive: 1 }, WEEK + DAY, 'REAL_VOLUME').reason)
      .toBe('INVALID_CANDLE');
  });
});

describe('provenance and activity ratios', () => {
  it('does not authorize legacy activity fields, even if marked EXCHANGE_VOL by another indicator', () => {
    const bars = series([1, 2, 3, 4], { volumeMode: undefined, volume: null, vol: 200, ofMode: 'EXCHANGE_VOL', volRatio: 9 });
    expect(anchoredVwap(bars, { kind: 'MANUAL', utcMs: WEEK }, WEEK + DAY, 'REAL_VOLUME').reason)
      .toBe('UNKNOWN_VOLUME_PROVENANCE');
    expect(rangeVolumeProfile(bars, { fromIndex: 0, toIndexExclusive: 4 }, WEEK + DAY, 'TICK_PROXY').reason)
      .toBe('UNKNOWN_VOLUME_PROVENANCE');
    expect(activityRatio(bars, WEEK + DAY, 'REAL_VOLUME', 3).ratio).toBeNull();
  });

  it('requires explicit completed flags, chronology, and one verified volume mode', () => {
    const anchor = { kind: 'MANUAL', utcMs: WEEK } as const;
    expect(anchoredVwap(series([1, 2], { closed: undefined }), anchor, WEEK + DAY, 'REAL_VOLUME').reason)
      .toBe('UNVERIFIED_CANDLE_CLOSE');
    const mixed = [flat(WEEK, 1, 4), flat(WEEK + HOUR, 1, 19, { volumeMode: 'VERIFIED_QUOTE_COUNT' })];
    const result = anchoredVwap(mixed, anchor, WEEK + DAY, 'REAL_VOLUME');
    expect(result.reason).toBe('MIXED_VOLUME_MODES');
    expect(result.points).toEqual([]);
    expect(anchoredVwap([mixed[1]!, mixed[0]!], anchor, WEEK + DAY, 'REAL_VOLUME').reason)
      .toBe('INVALID_CANDLE');
  });

  it('uses raw verified quote counts only with explicit Tick proxy and never assigns a participant or direction', () => {
    const bars = series([1, 2, 50, 8, 9000], { volumeMode: 'VERIFIED_QUOTE_COUNT', volRatio: 100 });
    const now = WEEK + 4 * HOUR;
    const result = activityRatio(bars, now, 'TICK_PROXY', 3);
    expect(result).toMatchObject({
      status: 'READY', basis: 'TICK_PROXY', currentVolume: 8, referenceVolume: 2, ratio: 4, t: WEEK + 3 * HOUR,
    });
    expect(activityRatio(bars, now, 'REAL_VOLUME', 3).reason).toBe('VOLUME_MODE_MISMATCH');
    expect(activityRatio(series([1, .25, 2, 8], { volumeMode: 'VERIFIED_QUOTE_COUNT' }), now, 'TICK_PROXY', 3).reason)
      .toBe('INVALID_VOLUME');
  });

  it('requires the full preceding baseline and preserves missing or zero references as unavailable', () => {
    const now = WEEK + DAY;
    expect(activityRatio(series([1, 2]), now, 'REAL_VOLUME', 3).reason).toBe('INSUFFICIENT_BASELINE');
    expect(activityRatio(series([0, 0, 1, 12]), now, 'REAL_VOLUME', 3).reason).toBe('ZERO_BASELINE');
    expect(activityRatio(series([1, 2, 10, 0]), now, 'REAL_VOLUME', 3).ratio).toBe(0);
  });
});
