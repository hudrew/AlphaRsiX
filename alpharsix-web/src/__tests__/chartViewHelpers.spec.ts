import { describe, expect, it } from 'vitest';
import {
  barDirectionClass,
  formatBarAmplitude,
  formatBarDeltaValue,
  formatDecimal,
  formatOptionalPrice,
  formatPrice,
  resolveAlignColor,
  resolveRsiColor
} from '@/components/chart/chartViewHelpers';

const PALETTE = {
  axisLabel: '#999',
  up: '#0f0',
  down: '#f00',
  accentBlue: '#00f'
};

describe('chartViewHelpers', () => {
  it('formats prices and optional decimals safely', () => {
    expect(formatPrice(2650.5, 2)).toBe('2650.50');
    expect(formatOptionalPrice(null, 2)).toBe('--');
    expect(formatOptionalPrice(Number.NaN, 2)).toBe('--');
    expect(formatDecimal(12.345, 1)).toBe('12.3');
  });

  it('computes bar direction, delta, and amplitude including zero guards', () => {
    expect(barDirectionClass({ o: 100, c: 105 })).toBe('up');
    expect(barDirectionClass({ o: 100, c: 99 })).toBe('down');
    expect(formatBarDeltaValue({ o: 100, c: 102.5 }, 2)).toBe('+2.50 (+2.50%)');
    expect(formatBarDeltaValue({ o: 0, c: 5 }, 2)).toBe('+5.00 (+0.00%)');
    expect(formatBarAmplitude({ h: 110, l: 100 })).toBe('10.00%');
    expect(formatBarAmplitude({ h: 10, l: 0 })).toBe('0.00%');
  });

  it('maps RSI and alignment thresholds to palette colors', () => {
    expect(resolveRsiColor(undefined, PALETTE)).toBe('#999');
    expect(resolveRsiColor(72, PALETTE)).toBe('#f00');
    expect(resolveRsiColor(28, PALETTE)).toBe('#0f0');
    expect(resolveRsiColor(50, PALETTE)).toBe('#00f');

    expect(resolveAlignColor(undefined, PALETTE)).toBe('#999');
    expect(resolveAlignColor(40, PALETTE)).toBe('#0f0');
    expect(resolveAlignColor(-40, PALETTE)).toBe('#f00');
    expect(resolveAlignColor(10, PALETTE)).toBe('#999');
  });
});
