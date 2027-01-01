import { ref, computed, type Ref } from 'vue';
import { apiRequest } from '@/api/client';
import type { Mt5AccountSummary, Mt5Overview } from '@/types/alpharsix';
import { reportClientIssue } from '@/utils/diagnostics';

export function createMt5Module(apiOnline: Ref<boolean>) {
  const mt5Overview = ref<Mt5Overview | null>(null);
  const mt5SelectedAccountId = ref<string>('');
  const mt5Loading = ref(false);
  let mt5RefreshInFlight = false;

  const mt5BtRunningCount = ref(0);
  const mt5BtVersion = ref(0);

  const mt5ActiveAccount = computed<Mt5AccountSummary | null>(() => mt5Overview.value?.activeAccount || null);
  const mt5Online = computed(() => Boolean(mt5ActiveAccount.value?.online));
  const mt5OpenPositionsCount = computed(() => Number(mt5ActiveAccount.value?.openPositionsCount || 0));
  const mt5FloatingPnl = computed(() => Number(mt5ActiveAccount.value?.floatingPnl || 0));

  async function refreshMt5Overview(accountId?: string, silent = true) {
    if (!apiOnline.value || mt5RefreshInFlight) return mt5Overview.value;
    if (accountId !== undefined) {
      mt5SelectedAccountId.value = accountId;
    }
    mt5RefreshInFlight = true;
    if (!silent) mt5Loading.value = true;
    try {
      const q = mt5SelectedAccountId.value
        ? `?accountId=${encodeURIComponent(mt5SelectedAccountId.value)}`
        : '';
      const res: Mt5Overview = await apiRequest(`/mt5/overview${q}`);
      mt5Overview.value = res;
      if (!mt5SelectedAccountId.value && res?.activeAccount?.accountId) {
        mt5SelectedAccountId.value = res.activeAccount.accountId;
      }
      return res;
    } catch (err: unknown) {
      reportClientIssue('useMt5Module:refreshMt5Overview', err);
      return mt5Overview.value;
    } finally {
      mt5RefreshInFlight = false;
      if (!silent) mt5Loading.value = false;
    }
  }

  async function setMt5StrategyMode(strategyId: string, desiredMode: string, reason?: string) {
    const res: Mt5Overview = await apiRequest(
      `/mt5/strategies/${encodeURIComponent(strategyId)}/mode`,
      'PUT',
      { desiredMode, reason: reason || '控制台切换策略开关' }
    );
    mt5Overview.value = res;
    return res;
  }

  async function updateMt5GlobalSettings(patch: Record<string, unknown>) {
    const res: Mt5Overview = await apiRequest('/mt5/global', 'PUT', patch);
    mt5Overview.value = res;
    return res;
  }

  async function saveMt5Strategy(strategy: Record<string, unknown>, editingId?: string) {
    const res: Mt5Overview = editingId
      ? await apiRequest(`/mt5/strategies/${encodeURIComponent(editingId)}`, 'PUT', strategy)
      : await apiRequest('/mt5/strategies', 'POST', strategy);
    mt5Overview.value = res;
    return res;
  }

  async function deleteMt5Strategy(strategyId: string) {
    const res: Mt5Overview = await apiRequest(`/mt5/strategies/${encodeURIComponent(strategyId)}`, 'DELETE');
    mt5Overview.value = res;
    return res;
  }

  async function toggleMt5Mock(enabled: boolean) {
    const res: Mt5Overview = await apiRequest('/mt5/mock', 'POST', { enabled });
    mt5Overview.value = res;
    if (!enabled) {
      mt5SelectedAccountId.value = res?.activeAccount?.accountId || '';
    }
    return res;
  }

  async function refreshMt5BtBadge() {
    if (!apiOnline.value) return;
    try {
      const ov = await apiRequest('/mt5/backtest/overview');
      mt5BtRunningCount.value = Number(ov?.runningJobCount || 0);
    } catch (err: unknown) {
      reportClientIssue('useMt5Module:refreshMt5BtBadge', err);
    }
  }

  return {
    mt5Overview,
    mt5SelectedAccountId,
    mt5Loading,
    mt5ActiveAccount,
    mt5Online,
    mt5OpenPositionsCount,
    mt5FloatingPnl,
    mt5BtRunningCount,
    mt5BtVersion,
    refreshMt5Overview,
    setMt5StrategyMode,
    updateMt5GlobalSettings,
    saveMt5Strategy,
    deleteMt5Strategy,
    toggleMt5Mock,
    refreshMt5BtBadge
  };
}
