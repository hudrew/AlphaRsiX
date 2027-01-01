export interface ClientDiagnosticEntry {
  scope: string;
  message: string;
  timestampUtcMs: number;
  meta?: Record<string, unknown>;
}

const MAX_DIAGNOSTIC_ENTRIES = 60;
const recentIssues: ClientDiagnosticEntry[] = [];

export function getErrorMessage(error: unknown, fallback = '未知错误'): string {
  if (error instanceof Error) return error.message || error.name || fallback;
  if (typeof error === 'string') return error || fallback;
  if (error && typeof error === 'object' && 'message' in error) {
    const msg = (error as { message?: unknown }).message;
    if (typeof msg === 'string' && msg) return msg;
  }
  try {
    const s = JSON.stringify(error);
    return s && s !== '{}' ? s : fallback;
  } catch {
    return String(error) || fallback;
  }
}

function normalizeErrorMessage(error: unknown): string {
  return getErrorMessage(error);
}

/**
 * Structured client-side diagnostic reporter used in place of silent `catch {}` blocks.
 * Stores a bounded in-memory ring buffer for troubleshooting without spamming production consoles.
 */
export function reportClientIssue(
  scope: string,
  error: unknown,
  meta?: Record<string, unknown>
): ClientDiagnosticEntry {
  const entry: ClientDiagnosticEntry = {
    scope,
    message: normalizeErrorMessage(error),
    timestampUtcMs: Date.now(),
    meta
  };
  recentIssues.push(entry);
  if (recentIssues.length > MAX_DIAGNOSTIC_ENTRIES) {
    recentIssues.splice(0, recentIssues.length - MAX_DIAGNOSTIC_ENTRIES);
  }
  if (typeof import.meta !== 'undefined' && import.meta.env?.DEV && import.meta.env?.MODE !== 'test') {
    console.warn(`[AlphaRsiX:${scope}] ${entry.message}`, meta ?? '');
  }
  return entry;
}

export function getRecentClientIssues(): readonly ClientDiagnosticEntry[] {
  return recentIssues;
}

export function clearRecentClientIssues(): void {
  recentIssues.length = 0;
}
