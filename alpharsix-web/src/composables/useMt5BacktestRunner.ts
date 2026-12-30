import { computed, reactive, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { apiRequest, downloadApiFile, downloadTextFile } from '@/api/client';

export interface JobOriginal {
  id: string;
  filename: string;
  kind: string;
  size: number;
}

export function readFileAsBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result || ''));
    reader.onerror = () => reject(new Error('读取文件失败'));
    reader.readAsDataURL(file);
  });
}

export function serializeRunnerSetContent(parameters: any[]): string {
  const lines = ['; Exported from Market Alpharsix MT5 Backtest Workbench'];
  for (const p of parameters || []) {
    if (!p?.name) continue;
    if (p.start || p.stop || p.optimize) {
      lines.push(`${p.name}=${p.value}||${p.start || ''}||${p.step || ''}||${p.stop || ''}||${p.optimize ? 'Y' : 'N'}`);
    } else {
      lines.push(`${p.name}=${p.value}`);
    }
  }
  return lines.join('\n') + '\n';
}

export interface UseMt5BacktestRunnerOptions {
  onAfterSubmit: () => Promise<void>;
}

/**
 * Runner form state, .set parsing/export, job queue polling, and original-file drawer loader
 * extracted from Mt5BacktestView.vue (Architecture Refactoring Plan P1-D).
 */
export function useMt5BacktestRunner(options: UseMt5BacktestRunnerOptions) {
  const jobs = ref<any[]>([]);
  const jobDrawerVisible = ref(false);
  const jobDrawerMode = ref<'curve' | 'files'>('curve');
  const copilotJobId = ref('');
  const selectedJobId = ref('');
  const selectedJob = computed(() => jobs.value.find((job) => job.jobId === selectedJobId.value));
  const jobDrawerTitle = computed(
    () => `${jobDrawerMode.value === 'curve' ? '回测净值曲线' : '回测原始文件'} · ${selectedJob.value?.name || ''}`
  );
  const jobFiles = ref<JobOriginal[]>([]);
  const jobFilesLoading = ref(false);
  const jobFileError = ref('');

  const todayIso = new Date().toISOString().slice(0, 10);
  const sixMonthsAgoIso = new Date(Date.now() - 180 * 86400_000).toISOString().slice(0, 10);

  const jobForm = reactive<any>({
    name: '',
    eaPath: 'MyTrendBreakoutEA.ex5',
    strategyId: '',
    symbols: ['XAUUSD'],
    timeframes: ['H1'],
    fromDate: sixMonthsAgoIso,
    toDate: todayIso,
    model: 4,
    executionMode: 0,
    spread: 0,
    deposit: 10000,
    currency: 'USD',
    leverage: '1:100',
    forwardMode: 0,
    forwardDate: '',
    optimization: 0,
    optimizationCriterion: 6,
    visual: false,
    mockRun: true,
    liveCurve: false,
    archiveMode: 'AUTO',
    parentArchiveId: '',
    notes: '',
    parameters: [
      { name: 'InpLots', value: '0.10', start: '0.05', step: '0.05', stop: '0.30', optimize: false },
      { name: 'InpStopLossPts', value: '320', start: '200', step: '40', stop: '480', optimize: true },
      { name: 'InpTakeProfitPts', value: '520', start: '320', step: '50', stop: '800', optimize: true },
      { name: 'InpMaxSpreadPts', value: '40', start: '20', step: '5', stop: '60', optimize: false }
    ]
  });

  const canStreamCurve = computed(
    () => !jobForm.mockRun && jobForm.optimization === 0 && jobForm.forwardMode === 0 && jobForm.model !== 3
  );
  const submittingJob = ref(false);

  function applyDatePreset(months: number) {
    const now = new Date();
    const from = new Date(now.getTime() - months * 30 * 86400_000);
    jobForm.fromDate = from.toISOString().slice(0, 10);
    jobForm.toDate = now.toISOString().slice(0, 10);
  }

  function addRunnerParamRow() {
    jobForm.parameters.push({ name: 'InpNewParam', value: '0', start: '', step: '', stop: '', optimize: false });
  }

  async function onUploadSetFileForRunner(ev: Event) {
    const input = ev.target as HTMLInputElement;
    const file = input.files?.[0];
    if (!file) return;
    try {
      const b64 = await readFileAsBase64(file);
      const res = await apiRequest('/mt5/backtest/set/parse', 'POST', { base64: b64 });
      jobForm.parameters = res.parameters || [];
      ElMessage.success(`已解析 ${res.count} 个 .set 参数`);
    } catch (e: any) {
      ElMessage.error(`解析 .set 失败: ${e.message}`);
    } finally {
      input.value = '';
    }
  }

  function downloadRunnerSet() {
    downloadTextFile(
      `${jobForm.eaPath.replace(/[^a-zA-Z0-9_-]/g, '_') || 'strategy'}.set`,
      serializeRunnerSetContent(jobForm.parameters)
    );
  }

  async function loadJobs() {
    const res = await apiRequest('/mt5/backtest/jobs');
    jobs.value = res.jobs || [];
  }

  async function submitBacktestJob() {
    if (submittingJob.value) return;
    if (!jobForm.symbols.length || !jobForm.timeframes.length) {
      ElMessage.warning('请至少选择一个品种和一个周期');
      return;
    }
    submittingJob.value = true;
    try {
      const res = await apiRequest('/mt5/backtest/jobs', 'POST', {
        ...jobForm,
        liveCurve: canStreamCurve.value && jobForm.liveCurve
      });
      ElMessage.success(`已提交 ${res.count} 个 MT5 回测任务`);
      await options.onAfterSubmit();
    } catch (e: any) {
      ElMessage.error(`提交失败: ${e.message}`);
    } finally {
      submittingJob.value = false;
    }
  }

  async function cancelJob(jobId: string) {
    try {
      const result = await apiRequest(`/mt5/backtest/jobs/${encodeURIComponent(jobId)}/cancel`, 'POST', {});
      if ((result.job ?? result).status === 'CANCELLED') ElMessage.success('已取消回测任务');
      else ElMessage.info('任务已进入归档或结束');
      await loadJobs();
    } catch (e: any) {
      ElMessage.error(e.message);
    }
  }

  function openJobDrawer(job: any, mode: 'curve' | 'files') {
    selectedJobId.value = job.jobId;
    jobDrawerMode.value = mode;
    jobDrawerVisible.value = true;
  }

  watch(
    () => [jobDrawerVisible.value, jobDrawerMode.value, selectedJobId.value, selectedJob.value?.status],
    async ([visible, mode, id], _, onCleanup) => {
      if (!visible || mode !== 'files' || !id) return;
      let active = true;
      onCleanup(() => { active = false; });
      jobFilesLoading.value = true;
      jobFileError.value = '';
      jobFiles.value = [];
      try {
        const result = await apiRequest(`/mt5/backtest/jobs/${encodeURIComponent(String(id))}/files`);
        if (active) jobFiles.value = result.files;
      } catch {
        if (active) jobFileError.value = '读取原始文件失败，请重新打开文件列表。';
      } finally {
        if (active) jobFilesLoading.value = false;
      }
    }
  );

  async function downloadJobOriginal(file: JobOriginal) {
    try {
      await downloadApiFile(
        `/mt5/backtest/jobs/${encodeURIComponent(selectedJobId.value)}/files/${encodeURIComponent(file.id)}`,
        file.filename
      );
    } catch (error) {
      ElMessage.error(error instanceof Error ? error.message : '下载原件失败');
    }
  }

  return {
    jobs,
    jobDrawerVisible,
    jobDrawerMode,
    copilotJobId,
    selectedJobId,
    selectedJob,
    jobDrawerTitle,
    jobFiles,
    jobFilesLoading,
    jobFileError,
    jobForm,
    canStreamCurve,
    submittingJob,
    applyDatePreset,
    addRunnerParamRow,
    onUploadSetFileForRunner,
    downloadRunnerSet,
    loadJobs,
    submitBacktestJob,
    cancelJob,
    openJobDrawer,
    downloadJobOriginal
  };
}
