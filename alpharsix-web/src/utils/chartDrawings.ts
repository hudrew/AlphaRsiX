export const CHART_DRAWING_LIMIT = 64;
export const FIB_LEVELS = [0, 0.236, 0.382, 0.5, 0.618, 0.786, 1] as const;
export type FibLevel = typeof FIB_LEVELS[number];

export type ChartDrawingPoint = { timeMs: number; price: number };
type DrawingAnchors = { id: string; from: ChartDrawingPoint; to: ChartDrawingPoint };
export type ChartDrawing = DrawingAnchors & (
  { kind: 'trend' } | { kind: 'fib'; levels: FibLevel[] }
);
export type ChartDrawingSegment = {
  id: string; kind: ChartDrawing['kind']; from: ChartDrawingPoint; to: ChartDrawingPoint; label: string;
};

const PREFIX = 'alpharsix.chart.drawings.v1.';
const ID = /^[a-z0-9-]{1,80}$/;
const SCOPE = /^[A-Za-z0-9._-]{1,64}$/;
type ReadStorage = Pick<Storage, 'getItem'>;
type WriteStorage = Pick<Storage, 'setItem'>;

export function chartDrawingStorageKey(symbol: string, timeframe: string): string | null {
  if (!SCOPE.test(symbol) || !SCOPE.test(timeframe)) return null;
  return PREFIX + symbol + ':' + timeframe;
}

export function validChartDrawingPoint(value: unknown): value is ChartDrawingPoint {
  if (typeof value !== 'object' || value === null) return false;
  const point = value as Partial<ChartDrawingPoint>;
  return typeof point.timeMs === 'number' && Number.isSafeInteger(point.timeMs)
    && point.timeMs >= 0 && point.timeMs <= 8_640_000_000_000_000
    && typeof point.price === 'number' && Number.isFinite(point.price);
}

export function validChartDrawingAnchors(
  kind: ChartDrawing['kind'], from: ChartDrawingPoint, to: ChartDrawingPoint,
): boolean {
  if (!validChartDrawingPoint(from) || !validChartDrawingPoint(to)) return false;
  if (from.timeMs === to.timeMs && from.price === to.price) return false;
  // A retracement needs a price swing and a horizontal span to show its levels.
  return kind !== 'fib' || (from.timeMs !== to.timeMs && from.price !== to.price);
}

function normalizeDrawings(raw: unknown): ChartDrawing[] {
  if (!Array.isArray(raw)) return [];
  const items: ChartDrawing[] = [];
  const ids = new Set<string>();
  for (const value of raw.slice(0, CHART_DRAWING_LIMIT)) {
    if (typeof value !== 'object' || value === null) continue;
    const { id, kind, from, to, levels } = value as Record<string, unknown>;
    if (typeof id !== 'string' || !ID.test(id) || ids.has(id) || (kind !== 'trend' && kind !== 'fib')) continue;
    if (!validChartDrawingPoint(from) || !validChartDrawingPoint(to) || !validChartDrawingAnchors(kind, from, to)) continue;
    if (kind === 'fib' && !Array.isArray(levels)) continue;
    ids.add(id);
    const anchors = { id, from: { timeMs: from.timeMs, price: from.price }, to: { timeMs: to.timeMs, price: to.price } };
    if (kind === 'trend') items.push({ ...anchors, kind });
    else {
      const allowed = FIB_LEVELS.filter(level => (levels as unknown[]).slice(0, 32).includes(level));
      items.push({ ...anchors, kind, levels: allowed });
    }
  }
  return items;
}

export function loadChartDrawings(storage: ReadStorage | null, symbol: string, timeframe: string): ChartDrawing[] {
  const key = chartDrawingStorageKey(symbol, timeframe);
  if (!storage || !key) return [];
  try {
    const raw = storage.getItem(key);
    if (!raw || raw.length > 65_536) return [];
    const envelope = JSON.parse(raw);
    return envelope?.version === 1 && envelope.symbol === symbol && envelope.timeframe === timeframe
      ? normalizeDrawings(envelope.drawings) : [];
  } catch { return []; }
}

export function saveChartDrawings(storage: WriteStorage | null, symbol: string, timeframe: string, values: ChartDrawing[]): boolean {
  const key = chartDrawingStorageKey(symbol, timeframe);
  if (!storage || !key) return false;
  try {
    storage.setItem(key, JSON.stringify({ version: 1, symbol, timeframe, drawings: normalizeDrawings(values) }));
    return true;
  } catch { return false; }
}

export function fibLevelLabel(level: FibLevel): string {
  return (Math.round(level * 1000) / 10).toString() + '%';
}

export function drawingSegments(drawings: ChartDrawing[]): ChartDrawingSegment[] {
  return normalizeDrawings(drawings).flatMap<ChartDrawingSegment>(drawing => {
    if (drawing.kind === 'trend') {
      return [{ id: drawing.id, kind: drawing.kind, from: drawing.from, to: drawing.to, label: '趋势线' }];
    }
    const left = Math.min(drawing.from.timeMs, drawing.to.timeMs);
    const right = Math.max(drawing.from.timeMs, drawing.to.timeMs);
    return drawing.levels.flatMap(level => {
      // 0% is at the end of the swing; 100% returns to its start.
      const price = (1 - level) * drawing.to.price + level * drawing.from.price;
      if (!Number.isFinite(price)) return [];
      return [{
        id: drawing.id + ':' + level, kind: drawing.kind,
        from: { timeMs: left, price }, to: { timeMs: right, price }, label: fibLevelLabel(level),
      }];
    });
  });
}
