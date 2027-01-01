<template>
  <div class="page-section">
    <AdminPageHeader
      :title="activeTab === 'warmup' ? '预热 Bar' : 'Tick 数据'"
      :subtitle="activeTab === 'warmup' ? '管理 H1 / H4 / D1 历史预热 Bar CSV，供引擎启动时无前视预热使用' : '扫描 MT5 Tick CSV 数据目录并执行格式、断档与点差质量体检'"
      :icon="activeTab === 'warmup' ? 'Files' : 'FolderOpened'"
    >
      <template #actions>
        <el-radio-group v-model="activeTab" size="small">
          <el-radio-button value="tick">Tick 数据 ({{ tickFiles.length }})</el-radio-button>
          <el-radio-button value="warmup">预热 Bar ({{ warmupFiles.length }})</el-radio-button>
        </el-radio-group>
        <el-button size="small" @click="loadFiles">重新扫描</el-button>
        <el-button size="small" type="primary" @click="openUpload(activeTab)">
          上传 {{ activeTab === 'warmup' ? '预热 Bar' : 'Tick' }} CSV
        </el-button>
      </template>
    </AdminPageHeader>

    <!-- UPLOAD + TICK CSV DIRECTORY -->
    <el-card v-if="activeTab === 'tick'" shadow="never">
      <template #header>
        <div class="card-hdr" style="flex-wrap: wrap; gap: 8px">
          <span class="card-hdr-title">MT5 Tick CSV 数据目录扫描 &amp; 数据质量体检</span>
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <el-tag effect="dark" type="info" class="mono">{{ tickDir }}</el-tag>
            <el-button size="small" type="primary" plain @click="openUpload('tick')">⬆ 上传 Tick CSV</el-button>
            <el-button size="small" @click="loadFiles">重新扫描</el-button>
          </div>
        </div>
      </template>

      <el-table :data="tickFiles" stripe size="small" empty-text="目录为空。可点击右上角「上传 Tick CSV」或将 MT5 导出的 Tick CSV 放入数据目录">
        <el-table-column prop="name" label="文件名" min-width="200">
          <template #default="{ row }"><code class="mono">{{ row.name }}</code></template>
        </el-table-column>
        <el-table-column prop="inferredSymbol" label="推断品种" width="110">
          <template #default="{ row }"><b>{{ row.inferredSymbol }}</b></template>
        </el-table-column>
        <el-table-column label="文件大小" width="120">
          <template #default="{ row }">{{ formatBytes(row.sizeBytes) }}</template>
        </el-table-column>
        <el-table-column label="最近修改 (UTC)" width="180">
          <template #default="{ row }"><span class="mono">{{ row.lastModifiedUtc.replace('T', ' ').slice(0, 19) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="235" fixed="right">
          <template #default="{ row }">
            <el-button size="small" plain :loading="inspectingFile === row.name" @click="inspectFile('tick', row.name)">数据体检</el-button>
            <el-button size="small" type="primary" @click="quickRunCsv(row.inferredSymbol)">启动回测</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- WARMUP BAR DIRECTORY -->
    <el-card v-else shadow="never">
      <template #header>
        <div class="card-hdr" style="flex-wrap: wrap; gap: 8px">
          <span class="card-hdr-title">历史 K 线预热种子目录（H1 / H4 / D1 Warmup Bars）</span>
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <el-tag effect="dark" type="info" class="mono">{{ warmupDir }}</el-tag>
            <el-button size="small" type="primary" plain @click="openUpload('warmup')">⬆ 上传预热 Bar CSV</el-button>
          </div>
        </div>
      </template>

      <el-table :data="warmupFiles" stripe size="small" empty-text="未放置历史预热 Bar CSV（可选：如 XAUUSD_H4.csv / XAUUSD_D1.csv）">
        <el-table-column prop="name" label="文件名" min-width="200">
          <template #default="{ row }"><code class="mono">{{ row.name }}</code></template>
        </el-table-column>
        <el-table-column prop="inferredSymbol" label="推断品种" width="110" />
        <el-table-column label="文件大小" width="120">
          <template #default="{ row }">{{ formatBytes(row.sizeBytes) }}</template>
        </el-table-column>
        <el-table-column label="最近修改 (UTC)" width="180">
          <template #default="{ row }"><span class="mono">{{ row.lastModifiedUtc.replace('T', ' ').slice(0, 19) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button size="small" plain :loading="inspectingFile === row.name" @click="inspectFile('warmup', row.name)">数据体检</el-button>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- UPLOAD DIALOG -->
    <el-dialog v-model="uploadDialogOpen" title="上传行情 CSV 数据文件" width="min(520px, 92vw)">
      <el-form label-position="top" size="small">
        <el-form-item label="目标目录">
          <el-radio-group v-model="uploadKind">
            <el-radio-button value="tick">Tick CSV (/data/ticks)</el-radio-button>
            <el-radio-button value="warmup">历史预热 Bar CSV (/data/warmup)</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="选择本地 .csv 文件（如 XAUUSD.csv 或 XAUUSD_H4.csv）">
          <input ref="fileInputRef" type="file" accept=".csv,text/csv" @change="onFileSelected" />
        </el-form-item>
        <el-form-item label="保存文件名（仅允许英文字母、数字、下划线与 .csv）">
          <el-input v-model="uploadFileName" placeholder="例如 XAUUSD.csv" class="mono" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="uploadDialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="uploading" :disabled="!selectedFile" @click="submitUpload">上传并原子落盘</el-button>
      </template>
    </el-dialog>

    <!-- DRY-RUN INSPECTION REPORT DIALOG -->
    <el-dialog v-model="inspectDialogOpen" :title="`CSV 数据质量体检报告 · ${inspectReport?.fileName || ''}`" width="min(860px, 94vw)">
      <div v-if="inspectReport" class="inspect-body">
        <div class="kpi-grid" style="margin-bottom: 12px">
          <div class="kpi-box">
            <div class="kpi-label">体检评级 / 格式</div>
            <div class="kpi-val" :style="{ color: inspectReport.healthStatus === 'HEALTHY' ? 'var(--apple-green)' : (inspectReport.healthStatus === 'WARN' ? 'var(--apple-orange)' : 'var(--apple-red)') }">
              {{ inspectReport.healthStatus }}
            </div>
            <div class="kpi-sub mono">{{ inspectReport.detectedFormat }} · {{ inspectReport.delimiter }}</div>
          </div>
          <div class="kpi-box">
            <div class="kpi-label">有效行 / 损坏 / 倒序</div>
            <div class="kpi-val mono">{{ Number(inspectReport.validRows || 0).toLocaleString() }}</div>
            <div class="kpi-sub">异常 {{ inspectReport.malformedRows }} · 倒序 {{ inspectReport.outOfOrderRows }}</div>
          </div>
          <div class="kpi-box">
            <div class="kpi-label">时间跨度 &amp; 交易日</div>
            <div class="kpi-val mono">{{ inspectReport.tradingDaysCount }} 天</div>
            <div class="kpi-sub">{{ inspectReport.spanHours }} 小时 · 断档(>300s) {{ inspectReport.gapCount }} 次</div>
          </div>
          <div class="kpi-box">
            <div class="kpi-label">点差分布 (pips)</div>
            <div class="kpi-val mono">{{ inspectReport.spreadMedianPips }} / {{ inspectReport.spreadMaxPips }}</div>
            <div class="kpi-sub">中位 / 最大 (P95: {{ inspectReport.spreadP95Pips }} · TickSize: {{ inspectReport.inferredRawTickSize }})</div>
          </div>
        </div>

        <el-alert
          v-for="(rec, idx) in (inspectReport.recommendations || [])"
          :key="idx"
          :type="inspectReport.healthStatus === 'HEALTHY' ? 'success' : (inspectReport.healthStatus === 'ERROR' ? 'error' : 'warning')"
          :title="rec"
          :closable="false"
          show-icon
          style="margin-bottom: 8px"
        />

        <div class="inspect-meta mono">
          起止时间 (UTC): {{ inspectReport.firstUtcIso }} → {{ inspectReport.lastUtcIso }} · 经纪商时区模式: {{ inspectReport.brokerTimeZoneMode }}
        </div>

        <div class="inspect-grid-2">
          <div>
            <div class="sub-hdr">Top-5 休市 / 数据断档 (>300s)</div>
            <el-table :data="inspectReport.topGaps || []" size="small" stripe empty-text="无超过 300s 的断档">
              <el-table-column prop="fromUtcIso" label="开始 (UTC)" min-width="155" />
              <el-table-column prop="durationMin" label="时长(分)" width="85" />
            </el-table>
          </div>
          <div>
            <div class="sub-hdr">Top-5 异常宽点差尖峰</div>
            <el-table :data="inspectReport.topSpreadSpikes || []" size="small" stripe empty-text="无异常扩点差记录">
              <el-table-column prop="utcIso" label="时间 (UTC)" min-width="155" />
              <el-table-column prop="spreadPips" label="点差(pips)" width="90" />
            </el-table>
          </div>
        </div>

        <div v-if="(inspectReport.previewLines || []).length" style="margin-top: 12px">
          <div class="sub-hdr">文件前 5 行原始样本</div>
          <pre class="preview-box mono">{{ (inspectReport.previewLines || []).join('\n') }}</pre>
        </div>
      </div>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { apiRequest, formatBytes } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useUrlTab } from '@/composables/useUrlTab';
import { getErrorMessage } from '@/utils/diagnostics';
import AdminPageHeader from '@/components/AdminPageHeader.vue';

interface DataFileEntry {
  name: string;
  inferredSymbol: string;
  sizeBytes: number;
  lastModifiedUtc: string;
}

interface CsvInspectReport {
  fileName?: string;
  healthStatus?: 'HEALTHY' | 'WARN' | 'ERROR' | string;
  detectedFormat?: string;
  delimiter?: string;
  validRows?: number;
  malformedRows?: number;
  outOfOrderRows?: number;
  tradingDaysCount?: number;
  spanHours?: number;
  gapCount?: number;
  spreadMedianPips?: number;
  spreadMaxPips?: number;
  spreadP95Pips?: number;
  inferredRawTickSize?: number;
  recommendations?: string[];
  firstUtcIso?: string;
  lastUtcIso?: string;
  brokerTimeZoneMode?: string;
  topGaps?: Array<{ fromUtcIso: string; durationMin: number }>;
  topSpreadSpikes?: Array<{ utcIso: string; spreadPips: number }>;
  previewLines?: string[];
}

const router = useRouter();
const store = useAlpharsixStore();
const { activeTab } = useUrlTab(['tick', 'warmup'] as const, 'tick');

const tickDir = ref('--');
const warmupDir = ref('--');
const tickFiles = ref<DataFileEntry[]>([]);
const warmupFiles = ref<DataFileEntry[]>([]);

const uploadDialogOpen = ref(false);
const uploadKind = ref<'tick' | 'warmup'>('tick');
const uploadFileName = ref('');
const selectedFile = ref<File | null>(null);
const uploading = ref(false);
const fileInputRef = ref<HTMLInputElement | null>(null);

const inspectDialogOpen = ref(false);
const inspectingFile = ref('');
const inspectReport = ref<CsvInspectReport | null>(null);

async function loadFiles() {
  try {
    const res = await apiRequest<{
      tickDir?: string;
      warmupDir?: string;
      tickFiles?: DataFileEntry[];
      warmupFiles?: DataFileEntry[];
    }>('/data/files');
    tickDir.value = res.tickDir || '--';
    warmupDir.value = res.warmupDir || '--';
    tickFiles.value = res.tickFiles || [];
    warmupFiles.value = res.warmupFiles || [];
  } catch (e: unknown) {
    ElMessage.error(`扫描数据目录失败: ${getErrorMessage(e)}`);
  }
}

function openUpload(kind: 'tick' | 'warmup') {
  uploadKind.value = kind;
  uploadFileName.value = '';
  selectedFile.value = null;
  if (fileInputRef.value) fileInputRef.value.value = '';
  uploadDialogOpen.value = true;
}

function onFileSelected(ev: Event) {
  const input = ev.target as HTMLInputElement;
  const f = input.files?.[0] || null;
  selectedFile.value = f;
  if (f && !uploadFileName.value) {
    uploadFileName.value = f.name;
  }
}

async function submitUpload() {
  if (!selectedFile.value) return;
  const fname = (uploadFileName.value || selectedFile.value.name).trim();
  if (!fname) {
    ElMessage.warning('请填写文件名');
    return;
  }
  uploading.value = true;
  try {
    const payload = new FormData();
    payload.set('file', selectedFile.value);
    payload.set('kind', uploadKind.value);
    payload.set('filename', fname);
    const data = await apiRequest<{ fileName: string; sizeBytes: number }>('/data/upload', 'POST', payload);
    ElMessage.success(`上传成功: ${data.fileName} (${formatBytes(data.sizeBytes)})`);
    uploadDialogOpen.value = false;
    await loadFiles();
  } catch (e: unknown) {
    ElMessage.error(`上传失败: ${getErrorMessage(e)}`);
  } finally {
    uploading.value = false;
  }
}

async function inspectFile(kind: 'tick' | 'warmup', filename: string) {
  inspectingFile.value = filename;
  try {
    inspectReport.value = await apiRequest<CsvInspectReport>('/data/inspect', 'POST', { kind, filename });
    inspectDialogOpen.value = true;
  } catch (e: unknown) {
    ElMessage.error(`体检失败: ${getErrorMessage(e)}`);
  } finally {
    inspectingFile.value = '';
  }
}

async function quickRunCsv(sym: string) {
  try {
    await apiRequest('/tasks', 'POST', {
      symbols: [sym], sourceMode: 'CSV', aiMode: 'mock', demoHours: 48, threads: 2, exportFeatures: false
    });
    ElMessage.success(`已提交 ${sym} CSV 回测任务`);
    store.markTasksSubmitted();
    router.push('/tasks');
  } catch (e: unknown) {
    ElMessage.error(getErrorMessage(e));
  }
}

onMounted(loadFiles);
</script>

<style scoped>
.inspect-meta { font-size: 11.5px; color: var(--text-secondary); margin: 8px 0 12px; }
.inspect-grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(340px, 1fr)); gap: 12px; }
.sub-hdr { font-size: 12.5px; font-weight: 600; color: var(--text-primary); margin-bottom: 6px; }
.preview-box {
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  border-radius: 8px;
  padding: 8px 10px;
  font-size: 11px;
  overflow-x: auto;
  margin: 0;
}
</style>
