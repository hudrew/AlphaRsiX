import { computed, reactive, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { apiRequest, downloadApiFile, downloadTextFile } from '@/api/client';
import { createLatestRequestGuard } from '@/composables/latestRequest';
import { readFileAsBase64 } from '@/composables/useMt5BacktestRunner';

export interface Mt5BacktestArchiveSummary {
  archiveId: string;
  name: string;
  eaName?: string;
  symbol?: string;
  timeframe?: string;
  versionTag?: string;
  archiveMode?: string;
  status?: string;
  starred?: boolean;
  tags?: string[];
  notes?: string;
  netProfit?: number;
  profitFactor?: number;
  winRate?: number;
  maxDrawdownPct?: number;
  totalTrades?: number;
  sharpeRatio?: number;
  createdAtUtcMs?: number;
  [key: string]: unknown;
}

export interface Mt5BacktestAiParamSuggestion {
  paramName: string;
  currentValue?: string | number;
  suggestedValue?: string | number;
  rationale?: string;
  [key: string]: unknown;
}

export interface Mt5BacktestAiReview {
  reviewId?: string;
  overallGrade?: string;
  summary?: string;
  paramSuggestions?: Mt5BacktestAiParamSuggestion[];
  createdAtUtcMs?: number;
  [key: string]: unknown;
}

export interface Mt5BacktestArchiveDetail {
  summary?: Mt5BacktestArchiveSummary;
  aiReviews?: Mt5BacktestAiReview[];
  eaSourceSnippet?: string;
  setContent?: string;
  equityCurve?: Array<Record<string, unknown>>;
  [key: string]: unknown;
}

export interface Mt5BacktestTradesPage {
  total: number;
  page: number;
  pageSize: number;
  items: Array<Record<string, unknown>>;
}

export interface Mt5BacktestApplyParamsResult {
  eaName?: string;
  symbol?: string;
  setContent?: string;
  [key: string]: unknown;
}

export interface Mt5BacktestImportForm {
  name: string;
  versionTag: string;
  eaName: string;
  symbol: string;
  timeframe: string;
  reportFilename: string;
  reportBase64: string;
  setFilename: string;
  setBase64: string;
  eaSourceSnippet: string;
  notes: string;
  starred: boolean;
}

export interface Mt5BacktestEditForm {
  archiveId: string;
  name: string;
  versionTag: string;
  tagsStr: string;
  notes: string;
  eaSourceSnippet: string;
}

export interface UseMt5BacktestArchivesOptions {
  loadOverview: () => Promise<void>;
  onArchiveSelectedForChart: (archiveId: string) => Promise<void>;
  onDetailLoaded?: (detail: Mt5BacktestArchiveDetail) => void;
  onFillRunnerFromAiParams: (
    summary: Mt5BacktestArchiveSummary | undefined,
    res: Mt5BacktestApplyParamsResult
  ) => void;
}

function toErrorMessage(error: unknown, fallback = '操作失败'): string {
  if (error instanceof Error && error.message) return error.message;
  if (typeof error === 'object' && error !== null && 'message' in error) {
    const msg = (error as { message?: unknown }).message;
    if (typeof msg === 'string' && msg) return msg;
  }
  return fallback;
}

/**
 * Archive query/filter/detail (with stale-response race protection), manual import/edit/delete/export,
 * AI review & param suggestion application, and multi-archive A/B comparison composable extracted from
 * Mt5BacktestView.vue (Architecture Refactoring Plan P1-D).
 */
export function useMt5BacktestArchives(options: UseMt5BacktestArchivesOptions) {
  const archives = ref<Mt5BacktestArchiveSummary[]>([]);
  const currentDetail = ref<Mt5BacktestArchiveDetail | null>(null);
  const selectedReviewIdx = ref(0);
  const tradesPage = ref<Mt5BacktestTradesPage>({ total: 0, page: 1, pageSize: 30, items: [] });
  const tradesFilter = reactive({ side: 'ALL', outcome: 'ALL' });

  const archiveFilter = reactive({
    q: '',
    symbol: 'ALL',
    archiveMode: 'ALL',
    status: 'ALL',
    starredOnly: false
  });

  const runningAi = ref(false);
  const aiReq = reactive({ modelId: '', customFocus: '' });
  const selectedAiParamNames = ref<string[]>([]);

  const selectedCompareIds = ref<string[]>([]);
  const comparing = ref(false);
  const comparingAi = ref(false);
  const compareData = ref<Record<string, unknown> | null>(null);
  const compareAiResult = ref<Record<string, unknown> | null>(null);

  const importDialogVisible = ref(false);
  const importing = ref(false);
  const importForm = reactive<Mt5BacktestImportForm>({
    name: '',
    versionTag: '',
    eaName: '',
    symbol: '',
    timeframe: '',
    reportFilename: '',
    reportBase64: '',
    setFilename: '',
    setBase64: '',
    eaSourceSnippet: '',
    notes: '',
    starred: true
  });

  const editDialogVisible = ref(false);
  const savingEdit = ref(false);
  const editForm = reactive<Mt5BacktestEditForm>({
    archiveId: '',
    name: '',
    versionTag: '',
    tagsStr: '',
    notes: '',
    eaSourceSnippet: ''
  });

  const detailRequestGuard = createLatestRequestGuard();
  const tradesRequestGuard = createLatestRequestGuard();

  const activeAiReview = computed<Mt5BacktestAiReview | null>(() => {
    const list = currentDetail.value?.aiReviews || [];
    return list[selectedReviewIdx.value] || list[0] || null;
  });

  async function loadArchives() {
    const qs = new URLSearchParams({
      q: archiveFilter.q || '',
      symbol: archiveFilter.symbol,
      archiveMode: archiveFilter.archiveMode,
      status: archiveFilter.status,
      starredOnly: String(archiveFilter.starredOnly)
    });
    const res = await apiRequest<{ archives?: Mt5BacktestArchiveSummary[] }>(`/mt5/backtest/archives?${qs.toString()}`);
    archives.value = res.archives || [];
  }

  async function loadTradesPage(page: number) {
    const id = currentDetail.value?.summary?.archiveId;
    if (!id) return;
    const current = tradesRequestGuard.begin();
    const qs = new URLSearchParams({
      page: String(page),
      pageSize: '30',
      side: tradesFilter.side,
      outcome: tradesFilter.outcome
    });
    const res = await apiRequest<Mt5BacktestTradesPage>(
      `/mt5/backtest/archives/${encodeURIComponent(id)}/trades?${qs.toString()}`
    );
    if (!current()) return;
    tradesPage.value = res;
  }

  async function fetchArchiveDetail(archiveId: string) {
    const current = detailRequestGuard.begin();
    const detail = await apiRequest<Mt5BacktestArchiveDetail>(`/mt5/backtest/archives/${encodeURIComponent(archiveId)}`);
    if (!current()) return;
    currentDetail.value = detail;
    selectedReviewIdx.value = 0;
    options.onDetailLoaded?.(detail);
    await loadTradesPage(1);
  }

  function toggleCompareId(archiveId: string) {
    const idx = selectedCompareIds.value.indexOf(archiveId);
    if (idx >= 0) {
      selectedCompareIds.value.splice(idx, 1);
    } else if (selectedCompareIds.value.length < 4) {
      selectedCompareIds.value.push(archiveId);
    }
  }

  function onArchiveSelectionChange(rows: Mt5BacktestArchiveSummary[]) {
    selectedCompareIds.value = rows.slice(0, 4).map((r) => r.archiveId);
  }

  async function toggleStar(row: Mt5BacktestArchiveSummary) {
    try {
      await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}`, 'PUT', { starred: !row.starred });
      await Promise.all([loadArchives(), options.loadOverview()]);
    } catch (e: unknown) {
      ElMessage.error(toErrorMessage(e));
    }
  }

  async function promoteArchive(row: Mt5BacktestArchiveSummary) {
    try {
      await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}/promote`, 'POST', { starred: true });
      ElMessage.success('已转为永久手动存档并星标锁定');
      await Promise.all([loadArchives(), options.loadOverview()]);
    } catch (e: unknown) {
      ElMessage.error(toErrorMessage(e));
    }
  }

  async function deleteArchive(row: Mt5BacktestArchiveSummary) {
    try {
      await ElMessageBox.confirm(
        row.starred
          ? `存档「${row.name}」已开启星标保护，确定强制永久删除吗？`
          : `确定删除回测存档「${row.name}」吗？`,
        '删除确认',
        { type: 'warning' }
      );
      await apiRequest(
        `/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}?force=${row.starred ? 'true' : 'false'}`,
        'DELETE'
      );
      ElMessage.success('已删除存档');
      if (currentDetail.value?.summary?.archiveId === row.archiveId) {
        currentDetail.value = null;
      }
      await Promise.all([loadArchives(), options.loadOverview()]);
    } catch (e: unknown) {
      if (e !== 'cancel') ElMessage.error(toErrorMessage(e, '删除失败'));
    }
  }

  async function exportArchiveZip(archiveId: string, jobId?: string) {
    try {
      const query = jobId ? `?jobId=${encodeURIComponent(jobId)}` : '';
      await downloadApiFile(
        `/mt5/backtest/archives/${encodeURIComponent(archiveId)}/export${query}`,
        `mt5_archive_${archiveId}.zip`
      );
    } catch (error: unknown) {
      ElMessage.error(toErrorMessage(error, '导出归档失败'));
    }
  }

  function openImportDialog() {
    Object.assign(importForm, {
      name: '', versionTag: '', eaName: '', symbol: '', timeframe: '',
      reportFilename: '', reportBase64: '', setFilename: '', setBase64: '',
      eaSourceSnippet: '', notes: '', starred: true
    });
    importDialogVisible.value = true;
  }

  async function onImportReportFile(ev: Event) {
    const file = (ev.target as HTMLInputElement).files?.[0];
    if (!file) return;
    importForm.reportFilename = file.name;
    importForm.reportBase64 = await readFileAsBase64(file);
  }

  async function onImportSetFile(ev: Event) {
    const file = (ev.target as HTMLInputElement).files?.[0];
    if (!file) return;
    importForm.setFilename = file.name;
    importForm.setBase64 = await readFileAsBase64(file);
  }

  async function submitManualImport() {
    if (importing.value) return;
    if (!importForm.reportBase64) {
      ElMessage.warning('请先选择 MT5 回测报告文件');
      return;
    }
    importing.value = true;
    try {
      const res = await apiRequest<{ archiveId: string }>('/mt5/backtest/archives/import', 'POST', { ...importForm });
      ElMessage.success(`手动存档成功: ${res.archiveId}`);
      importDialogVisible.value = false;
      await Promise.all([options.loadOverview(), loadArchives()]);
      await options.onArchiveSelectedForChart(res.archiveId);
    } catch (e: unknown) {
      ElMessage.error(`导入失败: ${toErrorMessage(e)}`);
    } finally {
      importing.value = false;
    }
  }

  async function openEditDialog(row: Mt5BacktestArchiveSummary) {
    const detail = await apiRequest<Mt5BacktestArchiveDetail>(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}`);
    Object.assign(editForm, {
      archiveId: row.archiveId,
      name: row.name,
      versionTag: row.versionTag || '',
      tagsStr: (row.tags || []).join(', '),
      notes: row.notes || '',
      eaSourceSnippet: detail.eaSourceSnippet || ''
    });
    editDialogVisible.value = true;
  }

  async function saveEditArchive() {
    savingEdit.value = true;
    try {
      await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(editForm.archiveId)}`, 'PUT', {
        name: editForm.name,
        versionTag: editForm.versionTag,
        tags: editForm.tagsStr.split(',').map((s: string) => s.trim()).filter(Boolean),
        notes: editForm.notes,
        eaSourceSnippet: editForm.eaSourceSnippet
      });
      ElMessage.success('存档信息已更新');
      editDialogVisible.value = false;
      await loadArchives();
      if (currentDetail.value?.summary?.archiveId === editForm.archiveId) {
        await fetchArchiveDetail(editForm.archiveId);
      }
    } catch (e: unknown) {
      ElMessage.error(toErrorMessage(e));
    } finally {
      savingEdit.value = false;
    }
  }

  async function triggerAiReview(forceRefresh: boolean) {
    const id = currentDetail.value?.summary?.archiveId;
    if (!id || runningAi.value) return;
    runningAi.value = true;
    try {
      const res = await apiRequest<{ fromCache?: boolean; review?: { overallGrade?: string } }>(
        `/mt5/backtest/archives/${encodeURIComponent(id)}/ai-review`,
        'POST',
        {
          modelId: aiReq.modelId,
          customFocus: aiReq.customFocus,
          forceRefresh
        }
      );
      ElMessage.success(
        res.fromCache
          ? '命中确定性缓存，已加载 AI 诊断报告'
          : `AI 诊断完成（评级 ${res.review?.overallGrade ?? '-'}）`
      );
      await Promise.all([fetchArchiveDetail(id), loadArchives(), options.loadOverview()]);
    } catch (e: unknown) {
      ElMessage.error(`AI 诊断失败: ${toErrorMessage(e)}`);
    } finally {
      runningAi.value = false;
    }
  }

  async function applySelectedAiParams(fillRunner: boolean) {
    const id = currentDetail.value?.summary?.archiveId;
    if (!id) return;
    try {
      const res = await apiRequest<Mt5BacktestApplyParamsResult>(
        `/mt5/backtest/archives/${encodeURIComponent(id)}/apply-ai-params`,
        'POST',
        {
          paramNames: selectedAiParamNames.value
        }
      );
      if (fillRunner) {
        options.onFillRunnerFromAiParams(currentDetail.value?.summary, res);
      } else {
        downloadTextFile(`${res.eaName ?? 'EA'}_${res.symbol ?? 'SYMBOL'}_ai_tuned.set`, res.setContent || '');
        ElMessage.success('已导出修改后的 .set 参数文件');
      }
    } catch (e: unknown) {
      ElMessage.error(toErrorMessage(e));
    }
  }

  async function runCompare() {
    if (selectedCompareIds.value.length < 2) return;
    comparing.value = true;
    compareAiResult.value = null;
    try {
      compareData.value = await apiRequest<Record<string, unknown>>('/mt5/backtest/compare', 'POST', {
        archiveIds: selectedCompareIds.value
      });
    } catch (e: unknown) {
      ElMessage.error(`对比失败: ${toErrorMessage(e)}`);
    } finally {
      comparing.value = false;
    }
  }

  async function runCompareAi() {
    if (selectedCompareIds.value.length < 2) return;
    comparingAi.value = true;
    try {
      if (!compareData.value) await runCompare();
      compareAiResult.value = await apiRequest<Record<string, unknown>>('/mt5/backtest/compare/ai-review', 'POST', {
        archiveIds: selectedCompareIds.value,
        modelId: aiReq.modelId
      });
      ElMessage.success('AI 多版本对比评审完成');
    } catch (e: unknown) {
      ElMessage.error(`AI 对比失败: ${toErrorMessage(e)}`);
    } finally {
      comparingAi.value = false;
    }
  }

  return {
    archives,
    archiveFilter,
    currentDetail,
    selectedReviewIdx,
    activeAiReview,
    tradesPage,
    tradesFilter,
    runningAi,
    aiReq,
    selectedAiParamNames,
    selectedCompareIds,
    comparing,
    comparingAi,
    compareData,
    compareAiResult,
    importDialogVisible,
    importing,
    importForm,
    editDialogVisible,
    savingEdit,
    editForm,
    loadArchives,
    loadTradesPage,
    fetchArchiveDetail,
    toggleCompareId,
    onArchiveSelectionChange,
    toggleStar,
    promoteArchive,
    deleteArchive,
    exportArchiveZip,
    openImportDialog,
    onImportReportFile,
    onImportSetFile,
    submitManualImport,
    openEditDialog,
    saveEditArchive,
    triggerAiReview,
    applySelectedAiParams,
    runCompare,
    runCompareAi
  };
}
