import { describe, expect, it } from 'vitest';
import { createLatestRequestGuard } from '@/composables/latestRequest';

describe('chart request guard', () => {
  it('ignores a slow response after a newer selection resolves', async () => {
    const guard = createLatestRequestGuard();
    let resolveOld!: (value: string) => void;
    const deferred = new Promise<string>((resolve) => { resolveOld = resolve; });
    let displayed = '';
    const isOldCurrent = guard.begin();
    const old = deferred.then((value) => { if (isOldCurrent()) displayed = value; });
    const isNewCurrent = guard.begin();
    if (isNewCurrent()) displayed = 'new symbol';
    resolveOld('old symbol');
    await old;
    expect(displayed).toBe('new symbol');
    guard.invalidate();
    expect(isNewCurrent()).toBe(false);
  });
});
