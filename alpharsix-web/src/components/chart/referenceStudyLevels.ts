export type StudyLevelGroup = 'day' | 'week' | 'session';
export type StudyLevel = {
  id: string; group: StudyLevelGroup; label: string; price: number;
  periodStartUtcMs: number; periodEndUtcMs: number; state: 'COMPLETED' | 'IN_PROGRESS'; source: string;
};
const definitions: Record<string, [StudyLevelGroup, string]> = {
  PDH: ['day', '前日高'], PDL: ['day', '前日低'], PDC: ['day', '前日收'],
  PWH: ['week', '前周高'], PWL: ['week', '前周低'], PMH: ['week', '前月高'], PML: ['week', '前月低'],
  ASIA_HIGH: ['session', '亚盘高'], ASIA_LOW: ['session', '亚盘低'],
  LONDON_HIGH: ['session', '欧盘高'], LONDON_LOW: ['session', '欧盘低'],
  NY_HIGH: ['session', '美盘高'], NY_LOW: ['session', '美盘低'],
};
const ts = (n: unknown): n is number => typeof n === 'number' && Number.isSafeInteger(n) && n > 0 && n < 8.64e15;
export function readStudyLevels(value: unknown, asOf: number): StudyLevel[] {
  if (!value || typeof value !== 'object' || !ts(asOf)) return [];
  const { asOfUtcMs, levels } = value as { asOfUtcMs?: number; levels?: unknown[] };
  if (!ts(asOfUtcMs) || asOfUtcMs > asOf || !Array.isArray(levels)) return [];
  const known = new Set<string>();
  const output: StudyLevel[] = [];
  for (const row of levels.slice(0, 40)) {
    if (!row || typeof row !== 'object') continue;
    const { id, state, price, periodStartUtcMs, periodEndUtcMs, source } = row as Record<string, unknown>;
    if (typeof id !== 'string' || !Object.hasOwn(definitions, id) || known.has(id)
      || state !== 'AVAILABLE' || typeof price !== 'number' || !Number.isFinite(price) || price <= 0
      || !ts(periodStartUtcMs) || !ts(periodEndUtcMs) || periodStartUtcMs >= periodEndUtcMs
      || periodStartUtcMs >= asOfUtcMs || (source !== 'D1' && source !== 'M1')) continue;
    const [group, label] = definitions[id];
    const complete = periodEndUtcMs <= asOfUtcMs;
    if (!complete && group !== 'session') continue;
    known.add(id);
    output.push({ id, group, label, price, periodStartUtcMs, periodEndUtcMs,
      state: complete ? 'COMPLETED' : 'IN_PROGRESS', source });
  }
  return output;
}
