import { describe, expect, it } from 'vitest';
import { aggregateConfirmedD1, longPeriodStudies, selectIntradaySession } from '../components/chart/chartPeriods';

const DAY = 86_400_000, MINUTE = 60_000;
const ts = (s: string) => Date.parse(s);
const bar = (t: number, span: number, n = 100) => ({ t, ct: t + span, o: n, h: n + 3, l: n - 2, c: n + 1 });
const day = (s: string, n = 100) => bar(ts(s), DAY, n);
const weekdays = (start: string, count: number) => Array.from({ length: count }, (_, i) => ts(start) + i * DAY)
  .filter(t => ![0, 6].includes(new Date(t).getUTCDay())).map((t, i) => bar(t, DAY, 100 + i));

describe('chart periods', () => {
  it('shows latest completed UTC display day and preserves visible time gaps', () => {
    const t = ts('2025-01-07T00:00:00Z');
    const input = [bar(t - MINUTE, MINUTE), bar(t, MINUTE), bar(t + 3 * MINUTE, MINUTE), bar(t + 4 * MINUTE, MINUTE)];
    const session = selectIntradaySession(input, 'run-1:XAUUSD', t + 4 * MINUTE);
    expect(session?.utcDate).toBe('2025-01-07');
    expect(session?.bars.map(b => [b.t, b.breakBefore])).toEqual([[t, false], [t + 3 * MINUTE, true]]);
    expect(session?.vwap).toBeNull();
    expect(session?.previousClose).toBeNull();
    expect(selectIntradaySession(input, 'run-2:XAUUSD', t + 4 * MINUTE)?.sessionId).not.toBe(session?.sessionId);
  });

  it('drops partial leading, missing weekday, and current weekly periods', () => {
    const first = weekdays('2025-01-07', 4);
    const full = weekdays('2025-01-13', 5);
    const next = weekdays('2025-01-20', 5);
    const asOf = ts('2025-01-25');
    expect(aggregateConfirmedD1([...first, ...full, ...next], 'W1', asOf)).toEqual([
      { ...day('2025-01-13'), complete: true, ct: ts('2025-01-18'), periodStart: ts('2025-01-13'),
        periodEnd: ts('2025-01-20'), h: 107, c: 105 },
    ]);
    expect(aggregateConfirmedD1(full.filter((_, i) => i !== 1), 'W1', asOf)).toEqual([]);
    const closures = new Set(['2025-01-14']);
    expect(aggregateConfirmedD1(full.filter((_, i) => i !== 1), 'W1', asOf, closures)).toHaveLength(1);
  });

  it('aggregates whole months and rejects duplicates or mixed D1 conventions', () => {
    const feb = weekdays('2025-02-01', 28);
    const mar = weekdays('2025-03-01', 31);
    expect(aggregateConfirmedD1([...feb, ...mar], 'MN1', ts('2025-03-31T12:00:00Z')))
      .toEqual([expect.objectContaining({ periodStart: ts('2025-02-01'), periodEnd: ts('2025-03-01'), complete: true })]);
    expect(aggregateConfirmedD1([...feb, feb[0]], 'MN1', ts('2025-03-02'))).toEqual([]);
    expect(aggregateConfirmedD1([...feb, bar(ts('2025-03-02T22:00:00Z'), DAY)], 'MN1', ts('2025-03-05'))).toEqual([]);
  });

  it('handles New York trading close dates before and after US daylight saving changes', () => {
    const before = Array.from({ length: 5 }, (_, i) => bar(ts('2025-03-02T22:00:00Z') + i * DAY, DAY));
    const after = Array.from({ length: 5 }, (_, i) => bar(ts('2025-03-09T21:00:00Z') + i * DAY, DAY));
    expect(aggregateConfirmedD1([...before, ...after], 'W1', ts('2025-03-17')).map(b => b.periodStart))
      .toEqual([ts('2025-03-03'), ts('2025-03-10')]);
  });

  it('keeps warm-up nulls and Donchian and EMA free of future bars', () => {
    const start = ts('2025-01-01');
    const input = Array.from({ length: 201 }, (_, i) => bar(start + i * DAY, DAY, i === 20 ? 500 : 100));
    const study = longPeriodStudies(input);
    expect(study[12].atr14Pct).toBeNull();
    expect(study[13].atr14Pct).toBeCloseTo(5 / 101 * 100);
    expect(study[18].ema20).toBeNull();
    expect(study[19].ema20).toBe(101);
    expect(study[19].donchian20).toBeNull();
    expect(study[20].donchian20).toEqual({ upper: 103, lower: 98 });
    expect(study[21].donchian20?.upper).toBe(503);
    expect(study[49].ema50).not.toBeNull();
    expect(study[55].donchian55?.upper).toBe(503);
    expect(study[198].ema200).toBeNull();
    expect(study[199].ema200).not.toBeNull();
    expect(longPeriodStudies(input.slice(0, 20))).toEqual(study.slice(0, 20));
  });
});
