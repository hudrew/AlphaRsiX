import { describe, expect, it } from 'vitest';
import { trendStudyLayers, type TrendStudyBar } from '@/components/chart/trendStudyLayers';

const T = 1_800_000_000_000;
const bar = (i: number, c = 100): TrendStudyBar => ({t:T+i*60_000,ct:T+(i+1)*60_000,o:c,h:c+1,l:c-1,c});
const base = Array.from({length:22}, (_, i) => bar(i));
const asOf = (i: number) => bar(i).ct;

describe('confirmed trend study layers', () => {
  it('uses SMA warmups of 10/20, known ATR widths and confirmed cutoff', () => {
    const r = trendStudyLayers(base, asOf(19));
    expect(r[8].supertrend).toBeNull();
    expect(r[9]).toMatchObject({supertrend:106,supertrendDirection:'DOWN',keltnerMid:null});
    expect(r[18].keltnerMid).toBeNull();
    expect(r[19]).toMatchObject({keltnerMid:100,keltnerUpper:104,keltnerLower:96});
    expect(r[20]).toEqual({...r[8],t:base[20].t});
  });

  it('uses true-range jumps, trails bands, and does not backpaint direction flips', () => {
    const rows = [...base, bar(22, 130), bar(23,132), bar(24,85)];
    const r = trendStudyLayers(rows, asOf(24));
    expect(r[22].supertrendDirection).toBe('UP');
    expect(r[22].supertrend).toBeCloseTo(130 - 3 * 4.9);
    expect(r[22].keltnerMid).toBeCloseTo(100 + 30 * (2/21));
    expect(r[22].keltnerUpper! - r[22].keltnerMid!).toBeCloseTo(2 * 3.45);
    expect(r[24].supertrendDirection).toBe('DOWN');
    expect(r.slice(0,22)).toEqual(trendStudyLayers(base, asOf(21)));
  });

  it('resets warmup on invalid, duplicate, and missing bars regardless of future rows', () => {
    const rows = [...base, {...bar(22),o:109}, ...Array.from({length:10}, (_,i)=>bar(23+i))];
    const r = trendStudyLayers(rows, asOf(32), 60_000);
    expect(r[22].supertrend).toBeNull();
    expect(r[31].supertrend).toBeNull();
    expect(r[32].supertrend).toBe(106);
    const broken = trendStudyLayers([...base, base[21], bar(22), bar(30)], asOf(31),60_000);
    expect(broken.slice(22).every(x=>x.supertrend == null && x.keltnerMid == null)).toBe(true);
  });
});
