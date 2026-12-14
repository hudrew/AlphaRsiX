import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  apiRequest,
  fetchDataJson,
  formatBjt,
  formatBytes,
  formatUtc,
  tfLabel,
  TFS
} from '@/api/client';

describe('api/client utilities and HTTP client', () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('formats timeframes, byte sizes, UTC and BJT timestamps', () => {
    expect(TFS).toHaveLength(8);
    expect(tfLabel('MICRO')).toBe('M1');
    expect(tfLabel('H4')).toBe('H4');

    expect(formatBytes(0)).toBe('0 B');
    expect(formatBytes(512)).toBe('512 B');
    expect(formatBytes(2048)).toBe('2.0 KB');
    expect(formatBytes(1.5 * 1024 * 1024)).toBe('1.5 MB');

    expect(formatUtc(0)).toBe('--');
    expect(formatBjt(0)).toBe('--');

    const ts = Date.UTC(2026, 5, 15, 14, 30, 45);
    expect(formatUtc(ts)).toBe('2026-06-15 14:30:45');
    expect(formatBjt(ts)).toBe('06-15 22:30:45');
  });

  it('uses browser same-origin credentials and ignores the legacy stored token', async () => {
    window.localStorage.setItem('alpharsix_admin_token', 'secret-token');
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(
        JSON.stringify({
          code: 0,
          message: 'OK',
          data: { status: 'UP' },
          traceId: 'tr-1',
          timestamp: 1700000000000
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );

    const res = await apiRequest<{ status: string }>('/system/status', 'POST', { ping: true });
    expect(res).toEqual({ status: 'UP' });

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/system/status');
    expect(init?.method).toBe('POST');
    const headers = init?.headers as Headers;
    expect(init?.credentials).toBe('same-origin');
    expect(headers.has('Authorization')).toBe(false);
    expect(headers.get('Content-Type')).toBe('application/json');
    expect(init?.body).toBe(JSON.stringify({ ping: true }));
  });

  it('apiRequest returns raw JSON when response is not wrapped in ApiResponse envelope', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ raw: 42 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' }
      })
    );

    const res = await apiRequest<{ raw: number }>('/legacy');
    expect(res).toEqual({ raw: 42 });
  });

  it('apiRequest throws enriched error with traceId on business error code or HTTP failure', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(
        JSON.stringify({
          code: 20001,
          message: '未找到指定品种',
          data: null,
          traceId: 'trace-xyz',
          timestamp: 1700000000000
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );

    await expect(apiRequest('/instruments/UNKNOWN')).rejects.toMatchObject({
      message: '未找到指定品种（Trace ID trace-xyz）',
      traceId: 'trace-xyz'
    });
  });

  it('apiRequest omits JSON Content-Type header for FormData uploads', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ uploaded: true }), { status: 200 })
    );
    const form = new FormData();
    form.append('file', new Blob(['hello']), 'ticks.csv');

    await apiRequest('/data/upload', 'POST', form);
    const headers = fetchMock.mock.calls[0][1]?.headers as Headers;
    expect(headers.get('Content-Type')).toBeNull();
  });

  it('fetchDataJson appends cache-busting query param and throws on HTTP error', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(new Response(JSON.stringify({ runId: 'r1' }), { status: 200 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ ok: true }), { status: 200 }))
      .mockResolvedValueOnce(new Response('not found', { status: 404 }));

    expect(await fetchDataJson('manifest.json')).toEqual({ runId: 'r1' });
    expect(String(fetchMock.mock.calls[0][0])).toMatch(/^\/data\/manifest\.json\?_t=\d+$/);

    expect(await fetchDataJson('slice.json?day=2026-01-02')).toEqual({ ok: true });
    expect(String(fetchMock.mock.calls[1][0])).toMatch(/^\/data\/slice\.json\?day=2026-01-02&_t=\d+$/);

    await expect(fetchDataJson('missing.json')).rejects.toThrow('HTTP 404 loading /data/missing.json');
  });
});
