/**
 * Shared price, monetary, and indicator formatting helpers across all views.
 */
export function fmtPrice(val: unknown, decimals?: number): string {
  const n = Number(val);
  if (!Number.isFinite(n)) return '--';
  const dp = decimals ?? (Math.abs(n) >= 100 ? 2 : Math.abs(n) >= 10 ? 3 : 5);
  return n.toFixed(dp);
}

export function fmtMoney(val: unknown, currency = ''): string {
  const n = Number(val);
  if (!Number.isFinite(n)) return '--';
  const formatted = n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  return currency ? `${formatted} ${currency}` : formatted;
}

export function fmtSignedMoney(val: unknown, currency = ''): string {
  const n = Number(val);
  if (!Number.isFinite(n)) return '--';
  const sign = n > 0 ? '+' : '';
  return `${sign}${fmtMoney(n, currency)}`;
}

export function rsiColor(val: unknown): string {
  const n = Number(val);
  if (!Number.isFinite(n)) return 'var(--text-secondary)';
  if (n >= 70) return 'var(--color-danger, #ef4444)';
  if (n <= 30) return 'var(--color-success, #22c55e)';
  return 'var(--text-primary)';
}
