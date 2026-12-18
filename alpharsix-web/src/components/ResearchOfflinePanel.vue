<template>
  <el-card shadow="never" style="margin-top: 16px">
    <template #header>
      <div class="card-hdr">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span class="card-hdr-title">离线研究试点产物复盘（output/research_pilot/ · 仅展示 SYNTHETIC / TRAIN）</span>
          <el-tag size="small" type="info">{{ runs.length }} 份批次</el-tag>
        </div>
        <el-button size="small" :loading="loading" @click="loadOffline">刷新离线批次</el-button>
      </div>
    </template>

    <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-bottom: 12px" />
    <el-empty
      v-else-if="!runs.length"
      description="暂无离线研究试点产物。在 WSL 中从仓库根目录执行 bash alpharsix-research/tools/run_xauusd_pilot.sh --out-dir output/research_pilot/<run_name> 后点击刷新即可在此复盘。"
    />
    <el-table v-else :data="runs" size="small" stripe>
      <el-table-column prop="runId" label="批次目录" min-width="180">
        <template #default="{ row }"><code class="mono">{{ row.runId }}</code></template>
      </el-table-column>
      <el-table-column label="分区 / 范围" width="215">
        <template #default="{ row }">
          <el-tag size="small" :type="row.classification === 'TRAIN' ? 'success' : 'info'" effect="plain">
            {{ row.classification }}
          </el-tag>
          <span style="margin-left: 6px; font-size: 12px">{{ row.universeScope }}</span>
        </template>
      </el-table-column>
      <el-table-column label="品种" width="130">
        <template #default="{ row }">{{ (row.symbols || []).join(', ') }}</template>
      </el-table-column>
      <el-table-column label="对账 / 样本" width="130">
        <template #default="{ row }">
          <el-tag size="small" :type="row.verified ? 'success' : 'danger'">
            {{ row.verified ? '0 差异' : '未核验' }}
          </el-tag>
          <span style="margin-left: 6px">{{ row.samples }}</span>
        </template>
      </el-table-column>
      <el-table-column label="宽表 / 试错" width="150">
        <template #default="{ row }">
          <span v-if="row.wideMeta">{{ row.wideMeta.feature_rows }} 行</span>
          <span v-else>—</span>
          <span v-if="row.trialCount != null" style="margin-left: 6px; color: var(--text-secondary)">
            ({{ row.trialCount }} 次探索)
          </span>
        </template>
      </el-table-column>
      <el-table-column label="更新时间 (UTC)" width="170">
        <template #default="{ row }"><span class="mono">{{ formatUtc(row.lastModifiedUtcMs) }}</span></template>
      </el-table-column>
      <el-table-column label="操作" width="110" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openDetail(row)">查看详情</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="detailOpen" :title="`离线研究试点详情 · ${activeRun?.runId || ''}`" width="min(900px, 94vw)">
      <template v-if="activeRun">
        <el-tabs v-model="detailTab">
          <el-tab-pane label="1. 运行摘要与功效" name="summary">
            <pre v-if="activeRun.summaryMarkdown" class="code-box">{{ activeRun.summaryMarkdown }}</pre>
            <div v-if="activeRun.powerReport" style="margin-top: 12px">
              <b>同步日块功效估算 (`power_report.json`)</b>
              <pre class="code-box">{{ JSON.stringify(activeRun.powerReport, null, 2) }}</pre>
            </div>
          </el-tab-pane>
          <el-tab-pane label="2. 分品种统计结论" name="results">
            <pre class="code-box">{{ JSON.stringify(activeRun.results || {}, null, 2) }}</pre>
          </el-tab-pane>
          <el-tab-pane :label="`3. 因子试错账本 (${activeRun.trialCount || 0})`" name="trials">
            <el-table :data="activeRun.recentTrials || []" size="small" stripe empty-text="暂无 trials_log.jsonl 记录">
              <el-table-column prop="factor_name" label="因子" width="130" />
              <el-table-column prop="horizon" label="视界" width="105" />
              <el-table-column prop="mode" label="模式" width="105" />
              <el-table-column label="因果扰动自检" width="110">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.causal_check_passed ? 'success' : 'danger'">
                    {{ row.causal_check_passed ? 'PASS' : 'FAIL' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="elapsed_ms" label="耗时 (ms)" width="95" align="right" />
              <el-table-column prop="reject_reason" label="拒绝原因 / 备注" min-width="160" />
            </el-table>
          </el-tab-pane>
        </el-tabs>
      </template>
    </el-dialog>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue';
import { apiRequest, formatUtc } from '@/api/client';

interface OfflineRun {
  runId: string;
  lastModifiedUtcMs: number;
  classification: string;
  universeScope: string;
  symbols: string[];
  costVersion: string;
  calendarDays: number;
  samples: number;
  verified: boolean;
  results: Record<string, unknown>;
  powerReport?: Record<string, unknown>;
  wideMeta?: { feature_rows?: number; label_rows?: number };
  summaryMarkdown?: string;
  trialCount?: number;
  recentTrials?: Array<Record<string, unknown>>;
}

const loading = ref(false);
const error = ref('');
const runs = ref<OfflineRun[]>([]);
const detailOpen = ref(false);
const detailTab = ref<'summary' | 'results' | 'trials'>('summary');
const activeRun = ref<OfflineRun | null>(null);

async function loadOffline() {
  loading.value = true;
  error.value = '';
  try {
    const res = await apiRequest<{ runs: OfflineRun[] }>('/research/offline');
    runs.value = res.runs || [];
  } catch (e) {
    error.value = e instanceof Error ? e.message : '读取离线研究产物失败';
  } finally {
    loading.value = false;
  }
}

function openDetail(run: OfflineRun) {
  activeRun.value = run;
  detailTab.value = 'summary';
  detailOpen.value = true;
}

onMounted(() => {
  void loadOffline();
});
</script>

<style scoped>
.code-box {
  background: var(--bg-subtle, rgba(128, 128, 128, 0.08));
  padding: 12px;
  border-radius: 6px;
  font-size: 12px;
  line-height: 1.55;
  overflow: auto;
  max-height: 360px;
  white-space: pre-wrap;
}
</style>
