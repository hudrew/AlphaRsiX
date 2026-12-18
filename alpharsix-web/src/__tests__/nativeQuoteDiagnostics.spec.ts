import { describe, expect, it } from 'vitest';
import {
  evaluateNativeQuoteDiagnostics,
  type NativeQuoteExpectation,
  type NativeQuotePoint,
  type NativeQuoteSnapshot
} from '../components/chart/nativeQuoteDiagnostics';

// Offline fixture emulates an already-approved transport. No broker data or connection.
const t = 1_800_000_000_000;
const expected: NativeQuoteExpectation = {
  symbol: 'XAUUSD.s', sourceId: 'approved-feed', contract: 'XAUUSD.s', generation: 'market-v42'
};
const baseline: NativeQuotePoint[] = Array.from({ length: 11 }, (_, i) => ({
  sequence: 500 + i,
  observedAtUtcMs: t - 10_000 + i * 1_000,
  availableAtUtcMs: t - 10_000 + i * 1_000,
  bid: 2900 + i / 4,
  ask: 2900.5 + i / 4
}));
function snapshot(quotes: readonly NativeQuotePoint[] = baseline): NativeQuoteSnapshot {
  return { schema: 'alpharsix.native-quotes.v1', provenance: 'BROKER_NATIVE',
    authorization: 'APPROVED', ...expected, quotes };
}
function evaluate(quotes: readonly NativeQuotePoint[] = baseline, now = t) {
  return evaluateNativeQuoteDiagnostics(snapshot(quotes), expected, now);
}
function blank(status: string, reason: string) {
  return { status, reason, spread: null, delta5s: null, delta10s: null,
    observedAtUtcMs: null, availableAtUtcMs: null, sourceId: null };
}
describe('native quote diagnostics', () => {
  it('requires an independently authorized identity and treats missing data as unavailable', () => {
    expect(evaluateNativeQuoteDiagnostics(snapshot(), null, t))
      .toEqual(blank('UNAVAILABLE', 'NO_AUTHORIZED_SOURCE'));
    expect(evaluateNativeQuoteDiagnostics(null, expected, t))
      .toEqual(blank('UNAVAILABLE', 'NO_SNAPSHOT'));
    expect(evaluate([])).toEqual(blank('UNAVAILABLE', 'NO_SNAPSHOT'));
  });
  it('accepts only the native approved contract and exact identity', () => {
    for (const override of [
      { provenance: 'SYNTHETIC' }, { provenance: 'M1_REBUILT' },
      { authorization: 'UNKNOWN' }, { schema: 'v0' }, { isSimulated: true }
    ]) expect(evaluateNativeQuoteDiagnostics({ ...snapshot(), ...override }, expected, t))
      .toEqual(blank('INVALID', 'UNTRUSTED_SNAPSHOT'));
    for (const name of ['generation', 'sourceId', 'contract', 'symbol'] as const) {
      expect(evaluateNativeQuoteDiagnostics({ ...snapshot(), [name]: 'different' }, expected, t))
        .toEqual(blank('INVALID', 'IDENTITY_MISMATCH'));
    }
  });
  it('computes signed net mid displacement and a point spread in quote units', () => {
    expect(evaluate()).toEqual({
      status: 'READY', reason: 'OK', spread: 0.5, delta5s: 1.25, delta10s: 2.5,
      observedAtUtcMs: t, availableAtUtcMs: t, sourceId: expected.sourceId
    });
    const declines = baseline.map((x, i) => ({ ...x, bid: 2900 - i / 4, ask: 2900.5 - i / 4 }));
    expect(evaluate(declines, t + 500)).toMatchObject({ status: 'READY', delta5s: -1.25, delta10s: -2.5 });
  });
  it('keeps exact zero as an observed result, not a fallback for incomplete history', () => {
    const locked = baseline.map(q => ({ ...q, bid: 2900, ask: 2900 }));
    expect(evaluate(locked)).toMatchObject({ status: 'READY', spread: 0, delta5s: 0, delta10s: 0 });
    expect(evaluate(locked.slice(5))).toMatchObject({
      status: 'INSUFFICIENT_HISTORY', spread: 0, delta5s: 0, delta10s: null
    });
    expect(evaluate(locked.slice(-1))).toMatchObject({
      status: 'INSUFFICIENT_HISTORY', spread: 0, delta5s: null, delta10s: null
    });
  });
  it('uses availability at the historical cutoff rather than later-arriving anchors', () => {
    const late = baseline.map((q, i) => i === 0 || i === 5
      ? { ...q, availableAtUtcMs: q.availableAtUtcMs + 500 } : q);
    expect(evaluate(late)).toMatchObject({
      status: 'INSUFFICIENT_HISTORY', spread: 0.5, delta5s: 1.5, delta10s: null
    });
  });
  it('uses native sequence as the tiebreaker for same-millisecond observations', () => {
    const tie = baseline.map((x, i) => i === 4
      ? { ...x, observedAtUtcMs: t - 5_000, availableAtUtcMs: t - 5_000 } : x);
    expect(evaluate(tie)).toMatchObject({ status: 'READY', delta5s: 1.25, delta10s: 2.5 });
  });
  it('rejects impossible timestamps, single-sided quotes and nonfinite/crossed values', () => {
    const head = baseline.at(-1)!;
    for (const override of [
      { bid: null }, { bid: 3000, ask: 2999 }, { bid: Infinity },
      { bid: 0 }, { ask: NaN }, { ask: '2903.0' }, { sequence: 520.5 },
      { availableAtUtcMs: t + 1 }, { observedAtUtcMs: t + 1 },
      { observedAtUtcMs: t, availableAtUtcMs: t - 1 }, { synthetic: true }
    ]) {
      const q = [...baseline.slice(0, -1), { ...head, ...override }];
      expect(evaluateNativeQuoteDiagnostics({ ...snapshot(), quotes: q }, expected, t))
        .toEqual(blank('INVALID', 'INVALID_QUOTE'));
    }
  });
  it('fails closed on duplicate/reversed sequences, clock reversals or holes', () => {
    const head = baseline.at(-1)!;
    const prior = baseline.at(-2)!;
    expect(evaluate([...baseline.slice(0, -1), { ...head, sequence: prior.sequence }]))
      .toEqual(blank('INVALID', 'OUT_OF_ORDER'));
    expect(evaluate([...baseline.slice(0, -1), { ...head, observedAtUtcMs: prior.observedAtUtcMs - 1 }]))
      .toEqual(blank('INVALID', 'OUT_OF_ORDER'));
    expect(evaluate(baseline.filter((_, i) => i !== 5))).toEqual(blank('INVALID', 'QUOTE_GAP'));
    const gap = baseline.slice(3).map((q, i) => i < 5 ? q : ({
      ...q, observedAtUtcMs: q.observedAtUtcMs + 2_000,
      availableAtUtcMs: q.availableAtUtcMs + 2_000
    }));
    expect(evaluate(gap, t + 2_000)).toEqual(blank('INVALID', 'QUOTE_GAP'));
  });
  it('fails closed for stale quotes and excessive declared limits', () => {
    expect(evaluate(baseline, t + 2_001)).toEqual(blank('STALE', 'QUOTE_STALE'));
    const q = [{ ...baseline[0], availableAtUtcMs: baseline[0].observedAtUtcMs + 2_001 }];
    expect(evaluate(q)).toEqual(blank('STALE', 'QUOTE_STALE'));
    expect(evaluateNativeQuoteDiagnostics(snapshot(), expected, t, { maxGapMs: Infinity }))
      .toEqual(blank('INVALID', 'INVALID_LIMITS'));
    expect(evaluateNativeQuoteDiagnostics(snapshot(), expected, t, { maxRows: 10 }))
      .toEqual(blank('INVALID', 'INVALID_QUOTE'));
  });
  it('handles independent stricter timing configuration without modifying the input', () => {
    const original = snapshot(baseline.map(q => Object.freeze({ ...q })));
    Object.freeze(original.quotes);
    Object.freeze(original);
    expect(evaluateNativeQuoteDiagnostics(original, expected, t, { maxGapMs: 999 }))
      .toEqual(blank('INVALID', 'QUOTE_GAP'));
    expect(evaluateNativeQuoteDiagnostics(original, expected, t, { maxGapMs: 1000 }))
      .toMatchObject({ status: 'READY', delta10s: 2.5 });
  });
});
