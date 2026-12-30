import { computed, reactive, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { apiRequest, downloadApiFile, downloadTextFile } from '@/api/client';
import { createLatestRequestGuard } from '@/composables/latestRequest';
import { readFileAsBase64 } from '@/composables/useMt5BacktestRunner';

export interface UseMt5BacktestArchivesOptions {
  loadOverview: () => Promise<void>;
  onArchiveSelectedForChart: (archiveId: string) => Promise<void>;
  onDetailLoaded?: (detail: any) => void;
  onFillRunnerFromAiParams: (summary: any, res: any) => void;
}

/**
 * Archive query/filter/detail (with stale-response race protection), manual import/edit/delete/export,
 * AI review & param suggestion application, and multi-archive A/B comparison composable extracted from
 * Mt5BacktestView.vue (Architecture Refactoring Plan P1-D).
 */
export function useMt5BacktestArchives(options: UseMt5BacktestArchivesOptions) {
  const archives = ref<any[]>([]);
  const currentDetail = ref<any>(null);
  const selectedReviewIdx = ref(0);
  const tradesPage = ref<any>({ total: 0, page: 1, pageSize: 30, items: [] });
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
  const compareData = ref<any>(null);
  const compareAiResult = ref<any>(null);

  const importDialogVisible = ref(false);
  const importing = ref(false);
  const importForm = reactive<any>({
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
  const editForm = reactive<any>({
    archiveId: '',
    name: '',
    versionTag: '',
    tagsStr: '',
    notes: '',
    eaSourceSnippet: ''
  });

  const detailRequestGuard = createLatestRequestGuard();
  const tradesRequestGuard = createLatestRequestGuard();

  const activeAiReview = computed(() => {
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
    const res = await apiRequest(`/mt5/backtest/archives?${qs.toString()}`);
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
    const res = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/trades?${qs.toString()}`);
    if (!current()) return;
    tradesPage.value = res;
  }

  async function fetchArchiveDetail(archiveId: string) {
    const current = detailRequestGuard.begin();
    const detail = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(archiveId)}`);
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

  function onArchiveSelectionChange(rows: any[]) {
    selectedCompareIds.value = rows.slice(0, 4).map((r) => r.archiveId);
  }

  async function toggleStar(row: any) {
    try {
      await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}`, 'PUT', { starred: !row.starred });
      await Promise.all([loadArchives(), options.loadOverview()]);
    } catch (e: any) {
      ElMessage.error(e.message);
    }
  }

  async function promoteArchive(row: any) {
    try {
      await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}/promote`, 'POST', { starred: true });
      ElMessage.success('已转为永久手动存档并星标锁定');
      await Promise.all([loadArchives(), options.loadOverview()]);
    } catch (e: any) {
      ElMessage.error(e.message);
    }
  }

  async function deleteArchive(row: any) {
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
    } catch (e: any) {
      if (e !== 'cancel') ElMessage.error(e?.message || '删除失败');
    }
  }

  async function exportArchiveZip(archiveId: string, jobId?: string) {
    try {
      const query = jobId ? `?jobId=${encodeURIComponent(jobId)}` : '';
      await downloadApiFile(
        `/mt5/backtest/archives/${encodeURIComponent(archiveId)}/export${query}`,
        `mt5_archive_${archiveId}.zip`
      );
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : '导出归档失败');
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
      const res = await apiRequest('/mt5/backtest/archives/import', 'POST', { ...importForm });
      ElMessage.success(`手动存档成功: ${res.archiveId}`);
      importDialogVisible.value = false;
      await Promise.all([options.loadOverview(), loadArchives()]);
      await options.onArchiveSelectedForChart(res.archiveId);
    } catch (e: any) {
      ElMessage.error(`导入失败: ${e.message}`);
    } finally {
      importing.value = false;
    }
  }

  async function openEditDialog(row: any) {
    const detail = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(row.archiveId)}`);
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
    } catch (e: any) {
      ElMessage.error(e.message);
    } finally {
      savingEdit.value = false;
    }
  }

  async function triggerAiReview(forceRefresh: boolean) {
    const id = currentDetail.value?.summary?.archiveId;
    if (!id || runningAi.value) return;
    runningAi.value = true;
    try {
      const res = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/ai-review`, 'POST', {
        modelId: aiReq.modelId,
        customFocus: aiReq.customFocus,
        forceRefresh
      });
      ElMessage.success(res.fromCache ? '命中确定性缓存，已加载 AI 诊断报告' : `AI 诊断完成（评级 ${res.review.overallGrade}）`);
      await Promise.all([fetchArchiveDetail(id), loadArchives(), options.loadOverview()]);
    } catch (e: any) {
      ElMessage.error(`AI 诊断失败: ${e.message}`);
    } finally {
      runningAi.value = false;
    }
  }

  async function applySelectedAiParams(fillRunner: boolean) {
    const id = currentDetail.value?.summary?.archiveId;
    if (!id) return;
    try {
      const res = await apiRequest(`/mt5/backtest/archives/${encodeURIComponent(id)}/apply-ai-params`, 'POST', {
        paramNames: selectedAiParamNames.value
      });
      if (fillRunner) {
        options.onFillRunnerFromAiParams(currentDetail.value.summary, res);
      } else {
        downloadTextFile(`${res.eaName}_${res.symbol}_ai_tuned.set`, res.setContent || '');
        ElMessage.success('已导出修改后的 .set 参数文件');
      }
    } catch (e: any) {
      ElMessage.error(e.message);
    }
  }

  async function runCompare() {
    if (selectedCompareIds.value.length < 2) return;
    comparing.value = true;
    compareAiResult.value = null;
    try {
      compareData.value = await apiRequest('/mt5/backtest/compare', 'POST', {
        archiveIds: selectedCompareIds.value
      });
    } catch (e: any) {
      ElMessage.error(`对比失败: ${e.message}`);
    } finally {
      comparing.value = false;
    }
  }

  async function runCompareAi() {
    if (selectedCompareIds.value.length < 2) return;
    comparingAi.value = true;
    try {
      if (!compareData.value) await runCompare();
      compareAiResult.value = await apiRequest('/mt5/backtest/compare/ai-review', 'POST', {
        archiveIds: selectedCompareIds.value,
        modelId: aiReq.modelId
      });
      ElMessage.success('AI 多版本对比评审完成');
    } catch (e: any) {
      ElMessage.error(`AI 对比失败: ${e.message}`);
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
