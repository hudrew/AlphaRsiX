import { describe, expect, it } from 'vitest';
import { assessmentMarkerAnchor } from '@/utils/assessmentMarker';

describe('closed candle annotation', () => {
  const bars = [{ t: 0, ct: 60 }, { t: 60, ct: 120 }, { t: 600, ct: 660 }];
  it('does not place a signal onto a candle which had not closed', () => {
    expect(assessmentMarkerAnchor(bars, 59)).toBe(-1);
    expect(assessmentMarkerAnchor(bars, 60)).toBe(0);
    expect(assessmentMarkerAnchor(bars, 117)).toBe(0);
    expect(assessmentMarkerAnchor(bars, 120)).toBe(1);
  });
  it('does not pin stale, gap, or invalid events to the slice edges', () => {
    for (const value of [180, 595, 721, NaN, null, '60']) {
      expect(assessmentMarkerAnchor(bars, value)).toBe(-1);
    }
  });
});
