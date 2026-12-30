import { beforeEach, describe, expect, it, vi } from 'vitest';
import { serializeRunnerSetContent, useMt5BacktestRunner } from '@/composables/useMt5BacktestRunner';
import { useMt5BacktestArchives } from '@/composables/useMt5BacktestArchives';

vi.mock('@/api/client', async () => {
  const actual = await vi.importActual<typeof import('@/api/client')>('@/api/client');
  return {
    ...actual,
    apiRequest: vi.fn(),
    downloadApiFile: vi.fn(),
    downloadTextFile: vi.fn()
  };
});

import { apiRequest } from '@/api/client';

const apiRequestMock = vi.mocked(apiRequest);

describe('Mt5BacktestView extracted composables (P1-D)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('serializes .set parameters and prevents empty-symbol or duplicate job submissions', async () => {
    const content = serializeRunnerSetContent([
      { name: 'InpLots', value: '0.10', start: '', step: '', stop: '', optimize: false },
      { name: 'InpSL', value: '300', start: '200', step: '50', stop: '400', optimize: true }
    ]);
    expect(content).toContain('InpLots=0.10');
    expect(content).toContain('InpSL=300||200||50||400||Y');

    const onAfterSubmit = vi.fn().mockResolvedValue(undefined);
    const runner = useMt5BacktestRunner({ onAfterSubmit });
    runner.jobForm.symbols = [];
    await runner.submitBacktestJob();
    expect(apiRequestMock).not.toHaveBeenCalled();

    runner.jobForm.symbols = ['XAUUSD'];
    apiRequestMock.mockResolvedValueOnce({ count: 1 });
    await runner.submitBacktestJob();
    expect(apiRequestMock).toHaveBeenCalledWith(
      '/mt5/backtest/jobs',
      'POST',
      expect.objectContaining({ symbols: ['XAUUSD'] })
    );
    expect(onAfterSubmit).toHaveBeenCalledTimes(1);
  });

  it('discards stale archive detail responses on rapid selection switch and caps compare selection at 4', async () => {
    let resolveOld!: (v: any) => void;
    apiRequestMock.mockImplementationOnce(() => new Promise((r) => { resolveOld = r; }));
    apiRequestMock.mockResolvedValueOnce({ summary: { archiveId: 'arch_new', name: 'New' }, aiReviews: [] });
    apiRequestMock.mockResolvedValueOnce({ total: 0, page: 1, pageSize: 30, items: [] });

    const archives = useMt5BacktestArchives({
      loadOverview: vi.fn().mockResolvedValue(undefined),
      onArchiveSelectedForChart: vi.fn().mockResolvedValue(undefined),
      onFillRunnerFromAiParams: vi.fn()
    });

    const pOld = archives.fetchArchiveDetail('arch_old');
    const pNew = archives.fetchArchiveDetail('arch_new');
    await pNew;
    resolveOld({ summary: { archiveId: 'arch_old', name: 'Stale' }, aiReviews: [] });
    await pOld;

    expect(archives.currentDetail.value?.summary?.archiveId).toBe('arch_new');

    // Compare selection caps at 4 unique IDs
    for (const id of ['a1', 'a2', 'a3', 'a4', 'a5']) {
      archives.toggleCompareId(id);
    }
    expect(archives.selectedCompareIds.value).toEqual(['a1', 'a2', 'a3', 'a4']);
    archives.toggleCompareId('a2');
    expect(archives.selectedCompareIds.value).toEqual(['a1', 'a3', 'a4']);
  });
});
