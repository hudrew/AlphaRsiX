/** Consume only a full-session closure calendar already approved by the pinned chart publisher. */
export interface ChartClosureScope {
  symbol: string;
  runId: string;
  generation: unknown;
  sourceId: unknown;
  convention: unknown;
  asOfUtcMs: number;
}
const dateKey = /^\d{4}-\d{2}-\d{2}$/;
function validDateKey(value: unknown): value is string {
  if (typeof value !== 'string' || !dateKey.test(value)) return false;
  const time = Date.parse(value);
  return Number.isFinite(time) && new Date(time).toISOString().slice(0,10) === value;
}

export function approvedChartClosedDateKeys(raw: unknown, scope: ChartClosureScope): ReadonlySet<string> {
  if (!raw || typeof raw !== 'object' || !scope.symbol || !scope.runId ||
      typeof scope.generation !== 'string' || !/^[0-9a-f]{32}$/.test(scope.generation) ||
      typeof scope.sourceId !== 'string' || !scope.sourceId ||
      !['UTC_24H','NY_17_V2'].includes(String(scope.convention)) ||
      !Number.isSafeInteger(scope.asOfUtcMs) || scope.asOfUtcMs <= 0) return new Set();
  const value = raw as Record<string, unknown>;
  if (value.schema !== 'alpharsix.chart-closures.v1' || value.kind !== 'APPROVED_FULL_SESSION_CLOSURES' ||
      value.symbol !== scope.symbol || value.runId !== scope.runId || value.generation !== scope.generation ||
      value.sourceId !== scope.sourceId || value.convention !== scope.convention ||
      typeof value.calendarVersion !== 'string' || !value.calendarVersion.trim() || value.calendarVersion.length > 80 ||
      typeof value.availableAtUtcMs !== 'number' || !Number.isSafeInteger(value.availableAtUtcMs) ||
      value.availableAtUtcMs <= 0 || value.availableAtUtcMs > scope.asOfUtcMs ||
      !Array.isArray(value.closedDateKeys) || value.closedDateKeys.length > 2048 ||
      !value.closedDateKeys.every(validDateKey)) return new Set();
  return new Set(value.closedDateKeys);
}
