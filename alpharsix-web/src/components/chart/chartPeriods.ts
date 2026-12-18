export type PeriodInputBar = {
  t: number;
  ct?: number;
  closed?: boolean | null;
  o: number;
  h: number;
  l: number;
  c: number;
};

export type ConfirmedPeriodInputBar = PeriodInputBar & { ct: number };
export type LongChartPeriod = 'W1' | 'MN1';

export type ChartPeriodBar = ConfirmedPeriodInputBar & {
  periodStart: number;
  periodEnd: number;
  complete: true;
};

const DAY = 86_400_000;
const MINUTE = 60_000;
const utcDay = (ms: number) => Math.floor(ms / DAY) * DAY;
const utcKey = (ms: number) => new Date(ms).toISOString().slice(0, 10);
const validTime = (ms: unknown): ms is number =>
  typeof ms === 'number' && Number.isSafeInteger(ms) && ms > 0 && ms < 8.64e15;

function confirmed(bar: PeriodInputBar, asOfMs: number): bar is ConfirmedPeriodInputBar {
  return !!bar && bar.closed !== false && validTime(bar.t) && validTime(bar.ct) && bar.t < bar.ct && bar.ct <= asOfMs
    && [bar.o, bar.h, bar.l, bar.c].every(x => Number.isFinite(x) && x > 0)
    && bar.l <= Math.min(bar.o, bar.c) && bar.h >= Math.max(bar.o, bar.c);
}

/** UTC display day, not the broker's market session. No previous-close/VWAP proxies. */
export function selectIntradaySession(bars: readonly PeriodInputBar[], scope: string, asOfMs = Date.now()) {
  if (!scope || !validTime(asOfMs)) return null;
  const completed = bars.filter((b): b is ConfirmedPeriodInputBar =>
    confirmed(b, asOfMs) && b.t % MINUTE === 0 && b.ct - b.t <= MINUTE,
  ).sort((a, b) => a.t - b.t);
  if (!completed.length) return null;
  const day = utcDay(completed[completed.length - 1].t);
  const inSession = completed.filter(b => b.t >= day);
  if (inSession.some((bar, i) => i > 0 && bar.t === inSession[i - 1].t)) return null;
  const utcDate = utcKey(day);
  return {
    sessionId: JSON.stringify(['utc-day-v1', scope, utcDate]),
    utcDate,
    bars: inSession.map((b, i) => ({ ...b, breakBefore: i > 0 && b.t - inSession[i - 1].t > MINUTE })),
    previousClose: null,
    vwap: null,
  };
}

function periodBounds(day: number, period: LongChartPeriod): [number, number] {
  const d = new Date(day);
  if (period === 'W1') {
    const monday = day - ((d.getUTCDay() + 6) % 7) * DAY;
    return [monday, monday + 7 * DAY];
  }
  const year = d.getUTCFullYear(), month = d.getUTCMonth();
  return [Date.UTC(year, month, 1), Date.UTC(year, month + 1, 1)];
}

const nyHours = new Intl.DateTimeFormat('en-US', {
  timeZone: 'America/New_York', hourCycle: 'h23', hour: '2-digit',
});

function d1Convention(bar: ConfirmedPeriodInputBar): 'UTC_MIDNIGHT' | 'NY_CLOSE' | null {
  if (bar.t % DAY === 0 && bar.ct === bar.t + DAY) return 'UTC_MIDNIGHT';
  const hour = 3_600_000;
  if (bar.t % hour === 0 && bar.ct % hour === 0
      && utcDay(bar.ct) === utcDay(bar.t) + DAY
      && nyHours.format(bar.t) === '17' && nyHours.format(bar.ct) === '17') return 'NY_CLOSE';
  return null;
}

/**
 * Only aggregate a single pinned batch's confirmed D1 bars. Verify a consistent
 * UTC-midnight or NY-close convention from exact open/close bounds; label NY
 * bars by their New York close date.
 * A period is complete only after the calendar boundary and if every weekday is
 * present or explicitly marked as a verified closure. The input must not mix feeds.
 */
export function aggregateConfirmedD1(
  bars: readonly PeriodInputBar[], period: LongChartPeriod, asOfMs = Date.now(),
  closedDateKeys: ReadonlySet<string> = new Set(),
): ChartPeriodBar[] {
  if (!validTime(asOfMs)) return [];
  const confirmedBars = bars.filter((b): b is ConfirmedPeriodInputBar => confirmed(b, asOfMs));
  if (!confirmedBars.length) return [];
  const convention = d1Convention(confirmedBars[0]);
  if (!convention || confirmedBars.some(b => d1Convention(b) !== convention)) return [];
  const byDay = new Map<number, ConfirmedPeriodInputBar>();
  const invalidPeriods = new Set<number>();
  const bounds = new Map<number, number>();
  for (const bar of bars) {
    if (!validTime(bar.t)) continue;
    const day = utcDay(bar.t) + (convention === 'NY_CLOSE' ? DAY : 0);
    const [start, end] = periodBounds(day, period);
    bounds.set(start, end);
    if (!confirmed(bar, asOfMs) || bar.ct - bar.t > 27 * 3_600_000 || byDay.has(day)) {
      invalidPeriods.add(start);
      continue;
    }
    byDay.set(day, bar);
  }
  const result: ChartPeriodBar[] = [];
  for (const [start, end] of [...bounds].sort(([a], [b]) => a - b)) {
    if (end > asOfMs || invalidPeriods.has(start)) continue;
    const days: ConfirmedPeriodInputBar[] = [];
    let complete = true;
    for (let day = start; day < end; day += DAY) {
      const weekday = new Date(day).getUTCDay();
      const tradingDay = weekday !== 0 && weekday !== 6 && !closedDateKeys.has(utcKey(day));
      const bar = byDay.get(day);
      if (Boolean(bar) !== tradingDay) {
        complete = false;
        break;
      }
      if (bar) days.push(bar);
    }
    if (!complete || !days.length || days.some((b, i) => i > 0 && b.t < days[i - 1].ct)) continue;
    const [first] = days, last = days[days.length - 1];
    if (last.ct > end) continue;
    result.push({ t: first.t, ct: last.ct, o: first.o, c: last.c,
      h: Math.max(...days.map(b => b.h)), l: Math.min(...days.map(b => b.l)),
      periodStart: start, periodEnd: end, complete: true });
  }
  return result;
}

type Channel = { upper: number; lower: number };
type LongStudiesPoint = {
  t: number;
  ema20: number | null;
  ema50: number | null;
  ema200: number | null;
  atr14Pct: number | null;
  donchian20: Channel | null;
  donchian55: Channel | null;
};

/** Causal EMA (SMA seed), Wilder ATR percent, and previous-bar Donchian channels. */
export function longPeriodStudies(bars: readonly PeriodInputBar[]): LongStudiesPoint[] {
  const lengths = [20, 50, 200] as const;
  const emas: Record<(typeof lengths)[number], number | null> = { 20: null, 50: null, 200: null };
  let atr: number | null = null, atrSeed = 0;
  return bars.map((bar, i) => {
    for (const n of lengths) {
      const prev = emas[n];
      if (i === n - 1) emas[n] = bars.slice(0, n).reduce((sum, b) => sum + b.c, 0) / n;
      else if (prev !== null) emas[n] = prev + (bar.c - prev) * (2 / (n + 1));
    }
    const prevClose = i ? bars[i - 1].c : null;
    const tr = prevClose === null ? bar.h - bar.l
      : Math.max(bar.h - bar.l, Math.abs(bar.h - prevClose), Math.abs(bar.l - prevClose));
    if (i < 14) atrSeed += tr;
    if (i === 13) atr = atrSeed / 14;
    else if (atr !== null) atr += (tr - atr) / 14;
    function donchian(n: number): Channel | null {
      if (i < n) return null;
      const window = bars.slice(i - n, i);
      return { upper: Math.max(...window.map(b => b.h)), lower: Math.min(...window.map(b => b.l)) };
    }
    return { t: bar.t, ema20: emas[20], ema50: emas[50], ema200: emas[200],
      atr14Pct: atr === null || bar.c <= 0 ? null : atr / bar.c * 100,
      donchian20: donchian(20), donchian55: donchian(55) };
  });
}

