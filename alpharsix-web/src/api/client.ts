export const TFS = ['MICRO', 'M5', 'M10', 'M15', 'M30', 'H1', 'H4', 'D1'] as const;

export function tfLabel(tf: string): string {
  return tf === 'MICRO' ? 'M1' : tf;
}

export const DIR_ICON: Record<string, string> = {
  BULLISH: '▲',
  BEARISH: '▼',
  NEUTRAL: '—'
};

export const DIR_CN: Record<string, string> = {
  BULLISH: '看涨',
  BEARISH: '看跌',
  NEUTRAL: '中性'
};

export const ALPHARSIX_CN: Record<string, string> = {
  HIGH_VOL_TREND: '单边爆发',
  HIGH_VOL_CHOP: '高波洗盘',
  NORMAL_MOMENTUM: '常规动量',
  LOW_VOL_RANGE: '低波盘整',
  HALT: '执行熔断'
};

export async function apiRequest<T = any>(
  path: string,
  method = 'GET',
  body?: unknown,
  extraHeaders?: Record<string, string>,
  signal?: AbortSignal
): Promise<T> {
  const headers = new Headers(extraHeaders);
  const opts: RequestInit = { method, headers, credentials: 'same-origin' };
  if (signal) opts.signal = signal;
  if (body instanceof Blob || body instanceof FormData) {
    opts.body = body;
  } else if (body !== undefined) {
    if (!headers.has('Content-Type')) {
      headers.set('Content-Type', 'application/json');
    }
    opts.body = JSON.stringify(body);
  }
  return readApiResponse<T>(await fetch(`/api${path}`, opts));
}

async function readApiResponse<T>(resp: Response): Promise<T> {
  const data = await resp.json().catch(() => ({}));
  const envelope = data && typeof data.code === 'number'
    && typeof data.timestamp === 'number' && typeof data.message === 'string';
  if (!resp.ok || (envelope && data.code !== 0)) {
    const message = (envelope ? data.message : data?.error) || `HTTP ${resp.status}`;
    const traceId = data?.traceId || resp.headers.get('X-Trace-Id');
    throw Object.assign(new Error(traceId ? `${message}（Trace ID ${traceId}）` : message), { traceId, status: resp.status });
  }
  return (envelope ? data.data : data) as T;
}

export async function downloadApiFile(path: string, filename: string): Promise<void> {
  const response = await fetch(`/api${path}`, { credentials: 'same-origin' });
  if (!response.ok) await readApiResponse(response);
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 1_000);
}

export async function fetchDataJson<T = any>(relativePath: string, signal?: AbortSignal): Promise<T> {
  const sep = relativePath.includes('?') ? '&' : '?';
  const resp = await fetch(`/data/${relativePath}${sep}_t=${Date.now()}`, { signal });
  if (!resp.ok) {
    throw new Error(`HTTP ${resp.status} loading /data/${relativePath}`);
  }
  return resp.json() as Promise<T>;
}

export function formatBytes(bytes: number): string {
  if (!bytes) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB'];
  let idx = 0;
  let v = bytes;
  while (v >= 1024 && idx < units.length - 1) {
    v /= 1024;
    idx++;
  }
  return `${v.toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
}

export function downloadTextFile(filename: string, content: string, mimeType = 'text/plain;charset=utf-8'): void {
  const blob = new Blob([content], { type: mimeType });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 1_000);
}

export function formatUtc(msOrIso: number | string | null | undefined): string {
  if (!msOrIso) return '--';
  const dt = new Date(msOrIso);
  if (Number.isNaN(dt.getTime())) return '--';
  return dt.toISOString().replace('T', ' ').slice(0, 19);
}

export function formatBjt(ms: number): string {
  if (!ms) return '--';
  return new Date(ms + 8 * 3600_000).toISOString().replace('T', ' ').slice(5, 19);
}
