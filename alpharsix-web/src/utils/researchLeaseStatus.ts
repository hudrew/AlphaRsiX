/** Read-only summary of the existing research list, which is capped at 50 visible rows. */
export function researchLeaseStatus(response: unknown, nowMs: number) {
  if (!response || typeof response !== 'object' || !Number.isFinite(nowMs)) return null;
  const data = response as { manage?: boolean; disabled?: boolean; tasks?: unknown; pending?: unknown };
  if (data.disabled === true || data.manage !== true || !Array.isArray(data.tasks)) return null;
  const summary = { visible: 0, expired: 0, unknown: 0, pending: typeof data.pending === 'number' && Number.isFinite(data.pending) && data.pending >= 0 ? data.pending : null };
  for (const item of data.tasks.slice(0, 50)) {
    if (!item || typeof item !== 'object') return null;
    const row = item as { state?: string; lease_until?: string | null };
    summary.visible++;
    if (row.state !== 'RUNNING' && row.state !== 'CANCELLING') continue;
    const lease = typeof row.lease_until === 'string' && /(?:Z|[+-]\d{2}:\d{2})$/.test(row.lease_until)
      ? Date.parse(row.lease_until) : NaN;
    if (!Number.isFinite(lease)) summary.unknown++;
    else if (lease <= nowMs) summary.expired++;
  }
  return summary;
}
