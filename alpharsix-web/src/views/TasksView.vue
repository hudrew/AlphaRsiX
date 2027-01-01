<template>
  <div class="page-section">
    <AdminPageHeader
      :title="activeTab === 'lab' ? '参数对比' : '任务与批次'"
      :subtitle="activeTab === 'lab' ? 'F4 双批次 A/B 指标/配置 Diff 与 2D 参数敏感性高原扫描' : '管理多品种全 8 周期 Java 引擎异步评估任务与历史批次归档回放'"
      :icon="activeTab === 'lab' ? 'Compass' : 'VideoPlay'"
    >
      <template #actions>
        <el-radio-group v-model="activeTab" size="small">
          <el-radio-button value="queue">任务与批次</el-radio-button>
          <el-radio-button value="lab">参数对比</el-radio-button>
        </el-radio-group>
        <el-button size="small" type="primary" @click="store.newTaskDialogOpen = true">
          + 新建引擎回测
        </el-button>
      </template>
    </AdminPageHeader>

    <template v-if="activeTab === 'queue'">
    <!-- 1. TASK QUEUE -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">实时回测任务队列</span>
          <div>
            <el-button size="small" @click="store.refreshRunsAndTasks">刷新队列</el-button>
            <el-button size="small" type="primary" @click="store.newTaskDialogOpen = true">+ 提交新回测任务</el-button>
          </div>
        </div>
      </template>

      <el-table :data="store.tasks" stripe size="small" empty-text="暂无新建后台任务，点击右上角「提交新回测任务」可立即异步执行">
        <el-table-column prop="taskId" label="任务ID" width="125">
          <template #default="{ row }"><code class="mono">{{ row.taskId }}</code></template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag
              size="small"
              effect="dark"
              :type="row.status === 'COMPLETED' ? 'success' : row.status === 'FAILED' ? 'danger' : 'warning'"
            >
              {{ row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="品种" min-width="160">
          <template #default="{ row }">{{ (row.symbols || []).join(', ') }}</template>
        </el-table-column>
        <el-table-column label="数据源 / AI" width="140">
          <template #default="{ row }">{{ row.sourceMode }} / <b>{{ row.aiMode }}</b></template>
        </el-table-column>
        <el-table-column prop="runId" label="关联批次" width="210">
          <template #default="{ row }"><code class="mono">{{ row.runId || '--' }}</code></template>
        </el-table-column>
        <el-table-column label="执行日志" min-width="280">
          <template #default="{ row }">
            <div class="log-box mono">
              <div v-for="(line, i) in row.logs" :key="i">{{ line }}</div>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- 2. HISTORICAL RUNS ARCHIVE -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">历史运行批次归档（支持一键切换全局视图、查看报告与清理）</span>
          <el-button size="small" @click="store.refreshRunsAndTasks">刷新归档</el-button>
        </div>
      </template>

      <el-table :data="store.runs" stripe size="small" empty-text="暂无历史批次归档">
        <el-table-column prop="runId" label="Run ID" width="225">
          <template #default="{ row }"><code class="mono">{{ row.runId }}</code></template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="row.active ? 'success' : 'info'" size="small" effect="dark">
              {{ row.active ? 'LIVE 来源' : '历史归档' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="ConfigHash" width="130">
          <template #default="{ row }"><code class="mono">{{ (row.configHash || '').slice(0, 12) }}</code></template>
        </el-table-column>
        <el-table-column prop="aiMode" label="AI 模式" width="90" />
        <el-table-column label="涵盖品种" min-width="180">
          <template #default="{ row }">{{ (row.symbols || []).map((s: { symbol: string }) => s.symbol).join(', ') }}</template>
        </el-table-column>
        <el-table-column label="创建时间 (UTC)" width="175">
          <template #default="{ row }"><span class="mono">{{ formatUtc(row.createdAtUtcMs) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="220" fixed="right">
          <template #default="{ row }">
            <el-button size="small" type="primary" @click="$router.push({ name: 'run-replay', params: { runId: row.runId } })">打开回放</el-button>
            <el-button size="small" @click="store.openReport(row.runId, 'summary')">汇总报告</el-button>
            <el-button v-if="!row.active" size="small" type="danger" plain @click="deleteRun(row.runId)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>
    </template>

    <!-- 3. F4 RESEARCH LAB: DUAL-RUN A/B DIFF & 2D PARAMETER SENSITIVITY GRID -->
    <el-card v-else shadow="never">
      <template #header>
        <span class="card-hdr-title">量化调优实验室（双批次 A/B 对比 &amp; 2D 参数敏感性高原热力图）</span>
      </template>

      <el-tabs v-model="labTab">
        <!-- TAB A: DUAL-RUN A/B DIFF -->
        <el-tab-pane label="双批次 A/B 指标与配置 Diff" name="diff">
          <div class="lab-bar">
            <span class="lbl">基准批次 (Base):</span>
            <el-select v-model="diffBase" size="small" style="width: 220px">
              <el-option label="active (当前活跃批次)" value="active" />
              <el-option v-for="r in store.runs" :key="r.runId" :label="r.runId" :value="r.runId" />
            </el-select>
            <span class="lbl">对比批次 (Target):</span>
            <el-select v-model="diffTarget" size="small" style="width: 220px">
              <el-option label="active (当前活跃批次)" value="active" />
              <el-option v-for="r in store.runs" :key="r.runId" :label="r.runId" :value="r.runId" />
            </el-select>
            <el-button size="small" type="primary" :loading="comparing" @click="runCompare">执行 A/B 对比</el-button>
          </div>

          <div v-if="diffResult">
            <div class="diff-summary mono">
              <span>总对比单元: <b>{{ diffResult.summary?.totalPairs }}</b></span>
              <span style="color: var(--apple-green)">改进: <b>{{ diffResult.summary?.improvedCount }}</b></span>
              <span style="color: var(--apple-red)">退化: <b>{{ diffResult.summary?.degradedCount }}</b></span>
              <span>红线通过数: {{ diffResult.summary?.baseGatesPassed }} → <b>{{ diffResult.summary?.targetGatesPassed }}</b>
                ({{ diffResult.summary?.gatesDelta >= 0 ? '+' : '' }}{{ diffResult.summary?.gatesDelta }})</span>
              <span>配置差异项: <b>{{ (diffResult.configDiffs || []).length }}</b></span>
            </div>

            <div v-if="(diffResult.configDiffs || []).length > 0" style="margin-bottom: 12px">
              <div class="sub-hdr">YAML 引擎参数差异 (Config Diff)</div>
              <el-table :data="diffResult.configDiffs" size="small" stripe max-height="180">
                <el-table-column prop="path" label="参数路径" min-width="240">
                  <template #default="{ row }"><code class="mono">{{ row.path }}</code></template>
                </el-table-column>
                <el-table-column prop="baseValue" label="基准值 (Base)" width="160" />
                <el-table-column prop="targetValue" label="对比值 (Target)" width="160">
                  <template #default="{ row }"><b class="mono" style="color: var(--apple-blue)">{{ row.targetValue }}</b></template>
                </el-table-column>
              </el-table>
            </div>

            <el-table :data="diffResult.deltas || []" size="small" stripe max-height="360">
              <el-table-column label="品种 / 周期" width="130">
                <template #default="{ row }"><b>{{ row.symbol }}</b> · {{ tfLabel(row.timeframe) }}</template>
              </el-table-column>
              <el-table-column label="TREND Prec 变化" width="175" align="right">
                <template #default="{ row }">
                  <span class="mono">{{ (row.baseTrendPrec * 100).toFixed(1) }}% → {{ (row.targetTrendPrec * 100).toFixed(1) }}%</span>
                  <span class="mono" :style="{ color: row.deltaTrendPrec >= 0 ? 'var(--apple-green)' : 'var(--apple-red)', marginLeft: '5px' }">
                    ({{ row.deltaTrendPrec >= 0 ? '+' : '' }}{{ (row.deltaTrendPrec * 100).toFixed(1) }}pp)
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="Δ_TC 分离度变化" width="175" align="right">
                <template #default="{ row }">
                  <span class="mono">{{ row.baseDeltaTc.toFixed(3) }} → {{ row.targetDeltaTc.toFixed(3) }}</span>
                  <b class="mono" :style="{ color: row.deltaTcDiff >= 0 ? 'var(--apple-green)' : 'var(--apple-red)', marginLeft: '5px' }">
                    ({{ row.deltaTcDiff >= 0 ? '+' : '' }}{{ row.deltaTcDiff.toFixed(3) }})
                  </b>
                </template>
              </el-table-column>
              <el-table-column label="常态净期望变化 ($/手)" width="185" align="right">
                <template #default="{ row }">
                  <span class="mono">{{ row.baseExpNormal.toFixed(2) }} → {{ row.targetExpNormal.toFixed(2) }}</span>
                  <span class="mono" :style="{ color: row.expNormalDiff >= 0 ? 'var(--apple-green)' : 'var(--apple-red)', marginLeft: '5px' }">
                    ({{ row.expNormalDiff >= 0 ? '+' : '' }}{{ row.expNormalDiff.toFixed(2) }})
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="红线状态" width="120" align="center">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.targetPassed ? 'success' : 'info'" effect="plain">
                    {{ row.basePassed ? 'PASS' : 'FAIL' }} → {{ row.targetPassed ? 'PASS' : 'FAIL' }}
                  </el-tag>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </el-tab-pane>

        <!-- TAB B: 2D PARAMETER SENSITIVITY GRID HEATMAP -->
        <el-tab-pane label="2D 参数敏感性高原扫描 (防过拟合)" name="grid">
          <div class="lab-bar">
            <el-select v-model="gridForm.symbol" size="small" style="width: 115px">
              <el-option v-for="s in symbolOptions" :key="s" :label="s" :value="s" />
            </el-select>
            <el-select v-model="gridForm.timeframe" size="small" style="width: 95px">
              <el-option v-for="tf in TFS" :key="tf" :label="tfLabel(tf)" :value="tf" />
            </el-select>
            <el-select v-model="gridForm.xParam" size="small" style="width: 225px" @change="onParamChange('x')">
              <el-option v-for="p in tunableParams" :key="p.key" :label="p.label" :value="p.key" />
            </el-select>
            <el-input v-model="gridForm.xValuesStr" size="small" style="width: 155px" class="mono" placeholder="1.10,1.25,1.40" />
            <el-select v-model="gridForm.yParam" size="small" style="width: 225px" @change="onParamChange('y')">
              <el-option v-for="p in tunableParams" :key="p.key" :label="p.label" :value="p.key" />
            </el-select>
            <el-input v-model="gridForm.yValuesStr" size="small" style="width: 155px" class="mono" placeholder="0.35,0.42,0.50" />
            <el-select v-model="gridMetric" size="small" style="width: 130px" @change="renderGridHeatmap">
              <el-option label="Δ_TC 分离度" value="deltaTcAtr" />
              <el-option label="TREND 准确率" value="trendPrecision" />
              <el-option label="常态净期望" value="netExpectancyNormal" />
            </el-select>
            <el-button size="small" type="primary" :loading="runningGrid" @click="runGridScan">启动 2D 网格扫描</el-button>
          </div>

          <div v-if="gridResult && (gridResult.cells || []).length > 0">
            <div class="diff-summary mono">
              <span>品种: <b>{{ gridResult.symbol }} · {{ tfLabel(gridResult.timeframe) }}</b> ({{ gridResult.sourceMode }})</span>
              <span>正 Δ_TC 高原占比: <b :style="{ color: (gridResult.plateauRatio || 0) >= 0.6 ? 'var(--apple-green)' : 'var(--apple-orange)' }">{{ ((gridResult.plateauRatio || 0) * 100).toFixed(0) }}%</b></span>
              <span v-if="gridResult.bestCell">最优格点: X={{ gridResult.bestCell.xValue }}, Y={{ gridResult.bestCell.yValue }} (Δ_TC={{ gridResult.bestCell.deltaTcAtr }}, Prec={{ (gridResult.bestCell.trendPrecision * 100).toFixed(1) }}%)</span>
              <span>耗时: {{ gridResult.elapsedMs }}ms</span>
            </div>
            <div ref="gridChartRef" style="width: 100%; height: 290px" />
          </div>
          <el-empty v-else description="选择两个引擎核心参数并点击「启动 2D 网格扫描」，验证参数高原稳定性" />
        </el-tab-pane>
      </el-tabs>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { reportClientIssue } from '@/utils/diagnostics';
import { ref, reactive, computed, nextTick, onMounted } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useThemeStore } from '@/stores/themeStore';
import { getChartPalette } from '@/styles/chartTheme';
import { apiRequest, formatUtc, TFS, tfLabel } from '@/api/client';
import { useECharts } from '@/composables/useECharts';
import { useUrlTab } from '@/composables/useUrlTab';
import AdminPageHeader from '@/components/AdminPageHeader.vue';

interface RunCompareSummary {
  totalPairs: number;
  improvedCount: number;
  degradedCount: number;
  baseGatesPassed: number;
  targetGatesPassed: number;
  gatesDelta: number;
}

interface RunConfigDiffItem {
  path: string;
  baseValue: unknown;
  targetValue: unknown;
}

interface RunCompareDeltaRow {
  symbol: string;
  timeframe: string;
  baseTrendPrec: number;
  targetTrendPrec: number;
  deltaTrendPrec: number;
  baseDeltaTc: number;
  targetDeltaTc: number;
  deltaTcDiff: number;
  baseExpNormal: number;
  targetExpNormal: number;
  expNormalDiff: number;
  basePassed: boolean;
  targetPassed: boolean;
}

interface RunCompareResult {
  summary?: RunCompareSummary;
  configDiffs?: RunConfigDiffItem[];
  deltas?: RunCompareDeltaRow[];
}

interface TunableParamOption {
  key: string;
  label: string;
  defaultValues?: Array<number | string>;
}

interface GridScanCell {
  xi: number;
  yi: number;
  xValue: number | string;
  yValue?: number | string;
  deltaTcAtr: number;
  trendPrecision: number;
  netExpectancyNormal: number;
}

interface GridScanResult {
  symbol: string;
  timeframe: string;
  sourceMode?: string;
  xParam: string;
  yParam?: string;
  xValues?: Array<number | string>;
  yValues?: Array<number | string>;
  plateauRatio?: number;
  bestCell?: GridScanCell;
  elapsedMs?: number;
  cells?: GridScanCell[];
}

function toErrorMessage(err: unknown, fallback = '操作失败'): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'object' && err !== null && 'message' in err) {
    const msg = (err as { message?: unknown }).message;
    if (typeof msg === 'string' && msg) return msg;
  }
  return fallback;
}

const store = useAlpharsixStore();
const themeStore = useThemeStore();

const { activeTab } = useUrlTab(['queue', 'lab'] as const, 'queue');
const labTab = ref<'diff' | 'grid'>('diff');
const diffBase = ref('active');
const diffTarget = ref('active');
const comparing = ref(false);
const diffResult = ref<RunCompareResult | null>(null);

const tunableParams = ref<TunableParamOption[]>([]);
const gridForm = reactive({
  symbol: 'XAUUSD',
  timeframe: 'M15',
  xParam: 'bar.trendEnterAtrRatio',
  xValuesStr: '1.10, 1.25, 1.40',
  yParam: 'bar.trendEnterEr10',
  yValuesStr: '0.35, 0.42, 0.50'
});
const gridMetric = ref<'deltaTcAtr' | 'trendPrecision' | 'netExpectancyNormal'>('deltaTcAtr');
const runningGrid = ref(false);
const gridResult = ref<GridScanResult | null>(null);
const gridChartRef = ref<HTMLElement | null>(null);

const symbolOptions = computed(() => {
  const list = store.activeSymbols.length ? store.activeSymbols : ['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY'];
  return list;
});

function onParamChange(axis: 'x' | 'y') {
  const key = axis === 'x' ? gridForm.xParam : gridForm.yParam;
  const found = tunableParams.value.find((p) => p.key === key);
  if (found && Array.isArray(found.defaultValues)) {
    const str = found.defaultValues.slice(0, 4).join(', ');
    if (axis === 'x') gridForm.xValuesStr = str;
    else gridForm.yValuesStr = str;
  }
}

async function runCompare() {
  comparing.value = true;
  try {
    diffResult.value = await apiRequest<RunCompareResult>(
      `/runs/compare?base=${encodeURIComponent(diffBase.value)}&target=${encodeURIComponent(diffTarget.value)}`
    );
  } catch (e: unknown) {
    ElMessage.error(`对比失败: ${toErrorMessage(e, '未知错误')}`);
  } finally {
    comparing.value = false;
  }
}

async function runGridScan() {
  runningGrid.value = true;
  try {
    gridResult.value = await apiRequest<GridScanResult>('/experiments/grid', 'POST', {
      symbol: gridForm.symbol,
      timeframe: gridForm.timeframe,
      xParam: gridForm.xParam,
      xValues: gridForm.xValuesStr,
      yParam: gridForm.yParam,
      yValues: gridForm.yValuesStr,
      sourceMode: 'AUTO',
      demoHours: 48
    });
    ElMessage.success(`2D 参数扫描完成 (${(gridResult.value.cells || []).length} 组)`);
    await nextTick();
    renderGridHeatmap();
  } catch (e: unknown) {
    ElMessage.error(`扫描失败: ${toErrorMessage(e, '未知错误')}`);
  } finally {
    runningGrid.value = false;
  }
}

const { render: renderGridHeatmap } = useECharts(gridChartRef, {
  onRender(chart) {
    const currentGrid = gridResult.value;
    if (!currentGrid || !(currentGrid.cells || []).length) return;
    const pal = getChartPalette(themeStore.isDark);
    const xLabels = (currentGrid.xValues || []).map(String);
    const yLabels = (currentGrid.yValues || []).length ? (currentGrid.yValues || []).map(String) : ['1D'];
    const cells = currentGrid.cells || [];
    const data = cells.map((c) => [c.xi, c.yi, Number(c[gridMetric.value] ?? 0)] as [number, number, number]);
    const vals = data.map((d) => d[2]);
    const minV = Math.min(...vals);
    const maxV = Math.max(...vals, minV + 0.01);

    chart.setOption({
      animation: false,
      backgroundColor: 'transparent',
      tooltip: {
        position: 'top',
        formatter: (p: { value?: [number, number, number] }) => {
          const val = p.value;
          if (!val) return '';
          const c = cells.find((item) => item.xi === val[0] && item.yi === val[1]);
          if (!c) return '';
          return `${currentGrid.xParam}=${c.xValue}<br/>${currentGrid.yParam || 'Y'}=${c.yValue ?? '-'}<br/>`
            + `Δ_TC: ${c.deltaTcAtr} ATR<br/>TREND Prec: ${(c.trendPrecision * 100).toFixed(1)}%<br/>`
            + `常态期望: $${c.netExpectancyNormal}`;
        }
      },
      grid: { left: 72, right: 24, top: 20, bottom: 44 },
      xAxis: { type: 'category', name: currentGrid.xParam, nameLocation: 'middle', nameGap: 26, data: xLabels, axisLabel: { color: pal.axisLabel } },
      yAxis: { type: 'category', data: yLabels, axisLabel: { color: pal.axisLabel } },
      visualMap: { min: minV, max: maxV, show: false, inRange: { color: ['#ef4444', '#f59e0b', '#22c55e'] } },
      series: [{
        type: 'heatmap',
        data,
        label: {
          show: true,
          color: '#fff',
          fontWeight: 600,
          formatter: (p: { value?: [number, number, number] }) => {
            const v = p.value?.[2] ?? 0;
            return gridMetric.value === 'trendPrecision' ? `${(v * 100).toFixed(1)}%` : Number(v).toFixed(2);
          }
        },
        itemStyle: { borderRadius: 4, borderWidth: 2, borderColor: pal.dark ? '#1c1c1e' : '#ffffff' }
      }]
    }, true);
  }
});

async function deleteRun(runId: string) {
  try {
    await ElMessageBox.confirm(`确认永久删除归档批次 ${runId} ？`, '删除确认', { type: 'warning' });
    await apiRequest(`/runs/${encodeURIComponent(runId)}`, 'DELETE');
    ElMessage.success(`已删除归档批次 ${runId}`);
    await store.refreshRunsAndTasks();
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(toErrorMessage(e, '删除失败'));
  }
}

onMounted(async () => {
  await store.refreshRunsAndTasks();
  if (store.runs.length >= 2) {
    diffBase.value = store.runs[1].runId;
    diffTarget.value = store.runs[0].runId;
  }
  try {
    const [pRes, gRes] = await Promise.all([
      apiRequest<{ params?: TunableParamOption[] }>('/experiments/params').catch(() => ({ params: [] })),
      apiRequest<GridScanResult | null>('/experiments/grid').catch(() => null)
    ]);
    tunableParams.value = pRes?.params || [];
    if (gRes && Array.isArray(gRes.cells) && gRes.cells.length > 0) {
      gridResult.value = gRes;
      await nextTick();
      renderGridHeatmap();
    }
  } catch (err: unknown) {
    reportClientIssue('TasksView:loadExperimentsGrid', err);
  }
});
</script>

<style scoped>
.log-box {
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  border-radius: 8px;
  padding: 6px 9px;
  font-size: 11px;
  color: var(--apple-blue);
  max-height: 92px;
  overflow-y: auto;
}
.lab-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.diff-summary {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  font-size: 12px;
  margin-bottom: 12px;
}
.sub-hdr { font-size: 12.5px; font-weight: 600; margin-bottom: 6px; }
</style>
