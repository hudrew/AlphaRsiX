import { describe, expect, it } from 'vitest';
import { analyzePriceAction, type PriceActionBar } from '@/components/chart/priceAction';

const T = 1_800_000_000_000;
const end = (i: number) => T + (i + 1) * 60_000;
function b(i: number, o: number, h: number, l: number, c: number, indicators: Partial<PriceActionBar> = {}): PriceActionBar {
  return { t: T + i * 60_000, ct: end(i), o, h, l, c, ...indicators };
}
const run = (bars: PriceActionBar[], i = bars.length - 1) => analyzePriceAction(bars, { asOfUtcMs: end(i) });

describe('closed-bar price action annotations', () => {
  it('separates body Harami from full-range inside bars, and detects both independently', () => {
    const mother = b(0, 110, 112, 98, 100);
    // Body is inside mother, but wick extends past mother.
    const bodyInside = b(1, 102, 114, 100, 105);
    expect(run([mother, bodyInside]).map(x => x.kind)).toEqual(['HARAMI']);
    // Both qualify, rather than relabeling any inside bar as a Harami.
    const fullyInside = b(1, 102, 110, 100, 105);
    expect(run([mother, fullyInside]).map(x => x.kind)).toEqual(['INSIDE_BAR', 'HARAMI']);
    const sameColor = b(1, 108, 110, 100, 103);
    expect(run([mother, sameColor]).map(x => x.kind)).toEqual(['INSIDE_BAR']);
  });

  it('recognizes close-confirmed engulfing and wick/body pins, never using a partial bar', () => {
    const rows = [b(0, 110, 112, 98, 100), b(1, 98, 114, 97, 112), b(2, 109, 113, 91, 112)];
    expect(run(rows, 1).map(x => x.kind)).toEqual(['ENGULFING']);
    const marks = run(rows);
    expect(marks.map(x => x.kind)).toEqual(['ENGULFING','PIN_BAR']);
    expect(marks.at(-1)).toMatchObject({timeUtcMs: rows[2].t, availableAtUtcMs: end(2), direction: 'BULLISH'});
  });

  it('sweeps a known pivot, breaks on close, and retests only on a later confirmed bar', () => {
    const rows = [
      b(0, 95, 99, 90, 96), b(1, 96, 100, 92, 98), b(2, 98, 105, 95, 101),
      b(3, 101, 102, 96, 98), b(4, 98, 101, 96, 100),
      b(5, 100, 107, 99, 104), b(6, 104, 110, 103, 109), b(7, 109, 112, 104, 111),
    ];
    const kinds = ['STRUCTURE_BREAK','SWEEP_RECLAIM','BREAKOUT_RETEST'];
    const filter = (cutoff: number) => run(rows,cutoff).filter(x => kinds.includes(x.kind));
    expect(filter(4)).toEqual([]);
    expect(filter(5)).toMatchObject([{kind:'SWEEP_RECLAIM', direction:'BEARISH', referencePrice:105}]);
    expect(filter(6).map(x => x.kind)).toEqual(['SWEEP_RECLAIM','STRUCTURE_BREAK']);
    expect(filter(7).at(-1)).toMatchObject({kind:'BREAKOUT_RETEST', direction:'BULLISH', timeUtcMs:rows[7].t, referencePrice:105});
  });

  it('keeps RSI and MACD disagreement independently visible, without backpainting', () => {
    const rows = [
      b(0, 100, 102, 98, 100), b(1, 100, 103, 97, 100),
      b(2, 100, 104, 94, 101, {rsi:20,macdHist:-3,volRatio:.6}),
      b(3, 101, 105, 96, 100), b(4, 100, 105, 98, 101),
      b(5, 101, 104, 96, 100),
      b(6, 100, 103, 92, 98, {rsi:31,macdHist:-4,volRatio:.8}),
      b(7, 98, 103, 95, 100), b(8, 100, 104, 96, 101),
    ];
    const opts = {categories:['divergence'] as const};
    expect(analyzePriceAction(rows, {...opts, asOfUtcMs:end(7)})).toEqual([]);
    const r = analyzePriceAction(rows, {...opts, asOfUtcMs:end(8)});
    expect(r).toEqual([{
      kind:'RSI_DIVERGENCE', direction:'BULLISH', timeUtcMs:rows[8].t, availableAtUtcMs:end(8),
      price:92,referencePrice:94,
      evidence:{olderPivotTimeUtcMs:rows[2].t,recentPivotTimeUtcMs:rows[6].t,olderIndicator:20,recentIndicator:31},
    }]);
    expect(analyzePriceAction(rows, {...opts, asOfUtcMs:end(8), includeVolumeProxy:true}).map(x => x.kind))
      .toEqual(['RSI_DIVERGENCE','VOLUME_PROXY_DIVERGENCE']);
    const absent = [...rows];
    absent[6] = {...absent[6],rsi:null};
    expect(analyzePriceAction(absent, {...opts, asOfUtcMs:end(8)})).toEqual([]);
  });

  it('fails closed on invalid, overlapped, duplicated or cross-gap candles and preserves every prefix', () => {
    const rows = [b(0,110,112,98,100), b(1,102,110,100,105), b(8,98,114,97,112)];
    expect(analyzePriceAction(rows,{asOfUtcMs:NaN})).toEqual([]);
    expect(analyzePriceAction(rows,{asOfUtcMs:end(8),maxGapMs:60_000}).map(x=>x.kind)).toEqual(['INSIDE_BAR','HARAMI']);
    const broken = [rows[0], {...rows[1],h:99}, rows[1], {...rows[2],t:rows[1].t}, rows[2]];
    expect(run(broken,8)).toEqual([]);
    const complete = run(rows,8);
    expect(run(rows,1)).toEqual(complete.filter(x=>x.availableAtUtcMs<=end(1)));
  });
});
