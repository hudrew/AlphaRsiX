import { describe, expect, it } from 'vitest';
import { researchLeaseStatus } from '@/utils/researchLeaseStatus';

describe('research lease monitoring', () => {
  const now = Date.parse('2026-12-18T10:00:00Z');
  it('only reports the existing manager projection and never derives leases from reader results', () => {
    expect(researchLeaseStatus({ manage: false, tasks: [] }, now)).toBeNull();
    expect(researchLeaseStatus({ disabled: true, manage: true, tasks: [] }, now)).toBeNull();
    expect(researchLeaseStatus({ manage: true, tasks: [], pending: 2 }, now)).toEqual({
      visible: 0, expired: 0, unknown: 0, pending: 2,
    });
  });
  it('counts actual lease deadlines for active states, keeping absent or local timestamps unknown', () => {
    const tasks = [
      { state: 'RUNNING', lease_until: '2026-12-18T10:00:00Z' },
      { state: 'CANCELLING', lease_until: '2026-12-18T17:59:00+08:00' },
      { state: 'RUNNING', lease_until: '2026-12-18T10:00:01Z' },
      { state: 'QUEUED', lease_until: '2026-12-18T09:00:00Z' },
      { state: 'RUNNING', lease_until: null },
      { state: 'RUNNING', lease_until: '2026-12-18T10:00:00' },
    ];
    expect(researchLeaseStatus({ manage: true, tasks }, now)).toEqual({
      visible: 6, expired: 2, unknown: 2, pending: null,
    });
  });
});
