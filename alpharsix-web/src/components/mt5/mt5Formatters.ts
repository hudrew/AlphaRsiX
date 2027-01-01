import type { Mt5OpenPosition, Mt5TradingStrategy } from './types';

export function pnlClass(v?: number): 'pnl-pos' | 'pnl-neg' | 'pnl-flat' {
  const n = Number(v || 0);
  if (n > 0.001) return 'pnl-pos';
  if (n < -0.001) return 'pnl-neg';
  return 'pnl-flat';
}

export function fmtMoney(v?: number): string {
  const n = Number(v || 0);
  return n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

export function fmtSignedMoney(v?: number): string {
  const n = Number(v || 0);
  const sign = n > 0 ? '+' : '';
  return `${sign}${n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
}

export function fmtSignedNum(v?: number, digits = 2): string {
  const n = Number(v || 0);
  const sign = n > 0 ? '+' : '';
  return `${sign}${n.toFixed(digits)}`;
}

export function formatDuration(sec?: number): string {
  const s = Math.max(0, Number(sec || 0));
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m`;
  const h = Math.floor(m / 60);
  const rm = m % 60;
  if (h < 24) return `${h}h ${rm}m`;
  const d = Math.floor(h / 24);
  return `${d}d ${h % 24}h`;
}

export function modeLabel(mode: string): string {
  if (mode === 'ON') return '运行中';
  if (mode === 'PAUSE_NEW') return '只平不开';
  return '已关闭';
}

export function modeTagType(mode: string): 'success' | 'warning' | 'danger' | 'info' {
  if (mode === 'ON') return 'success';
  if (mode === 'PAUSE_NEW') return 'warning';
  return 'danger';
}

export function syncLabel(status: string): string {
  if (status === 'SYNCED') return '已同步';
  if (status === 'SYNCING') return '同步中…';
  if (status === 'UNBOUND') return '待上报';
  return '离线';
}

export function filterMt5Strategies(strategies: Mt5TradingStrategy[], keyword: string): Mt5TradingStrategy[] {
  const kw = keyword.trim().toLowerCase();
  if (!kw) return strategies;
  return strategies.filter(
    (s) =>
      String(s.name || '').toLowerCase().includes(kw) ||
      String(s.symbol || '').toLowerCase().includes(kw) ||
      String(s.magicNumber || '').includes(kw)
  );
}

export function filterMt5Positions(
  positions: Mt5OpenPosition[],
  strategyFilter: string,
  symbolFilter: string,
  sideFilter: string
): Mt5OpenPosition[] {
  return positions.filter((p) => {
    if (strategyFilter !== 'ALL' && String(p.magicNumber) !== strategyFilter) return false;
    if (symbolFilter !== 'ALL' && p.symbol !== symbolFilter) return false;
    if (sideFilter !== 'ALL' && p.side !== sideFilter) return false;
    return true;
  });
}

export function toMt5ErrorMessage(err: unknown): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'string' && err) return err;
  return String(err ?? '未知错误');
}
