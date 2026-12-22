import { describe, expect, it } from 'vitest';
import { parseSetToParamBoundRows, serializeParamBoundRows } from '@/utils/alphaRsiSetParser';

describe('alphaRsiSetParser', () => {
  it('parses MT5 .set numeric parameters and optimization ranges while skipping comments and strings', () => {
    const setText = [
      '; MT5 strategy inputs',
      'InpComment=GoldBreakout',
      'InpMaxSpreadAtrRatio=0.35||0.15||0.05||0.50||Y',
      'InpBreakoutBars=12||6||2||24||N',
      'InpMinAtrPips=8.5'
    ].join('\n');

    const rows = parseSetToParamBoundRows(setText);
    expect(rows.map((r) => r.key)).toEqual(['InpMaxSpreadAtrRatio', 'InpBreakoutBars', 'InpMinAtrPips']);

    expect(rows[0]).toMatchObject({
      key: 'InpMaxSpreadAtrRatio',
      enabled: true,
      min: 0.15,
      max: 0.5,
      step: 0.05,
      integer: false
    });
    expect(rows[1]).toMatchObject({
      key: 'InpBreakoutBars',
      enabled: false,
      min: 6,
      max: 24,
      step: 2,
      integer: true
    });
    expect(rows[2].min).toBeLessThan(rows[2].max);
    expect(rows[2].step).toBeGreaterThan(0);
  });

  it('preserves saved paramBounds and rejects invalid bounds on serialization', () => {
    const rows = parseSetToParamBoundRows('InpAtrMult=1.5\n', {
      InpAtrMult: { min: 1.0, max: 3.0, step: 0.25, integer: false },
      InpExtraSaved: { min: 2, max: 10, step: 1, integer: true }
    });
    expect(rows).toHaveLength(2);
    expect(rows[0].enabled).toBe(true);
    expect(rows[1].key).toBe('InpExtraSaved');

    const ok = serializeParamBoundRows(rows);
    expect(ok.error).toBeNull();
    expect(ok.bounds.InpAtrMult).toEqual({ min: 1.0, max: 3.0, step: 0.25, integer: false });

    const bad = serializeParamBoundRows([
      { key: 'InpBad', baseValue: '10', enabled: true, min: 10, max: 5, step: 1, integer: true }
    ]);
    expect(bad.error).toContain('Min < Max');
  });
});
