<template>
  <div class="page-section">
    <el-alert v-if="!statusCurrent" :title="statusNotice" :type="store.systemStatusState === 'UNCHECKED' ? 'info' : 'warning'" :closable="false" show-icon />
    <!-- TOP OPS KPI STRIP -->
    <div v-if="store.sysStatus" class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">Admin 服务 &amp; SSE 实时流</div>
        <div class="kpi-val" :style="{ color: statusCurrent && store.sysStatus.status === 'UP' ? 'var(--apple-green)' : 'var(--apple-orange)' }">
          {{ statusCurrent ? (store.sysStatus.status === 'UP' ? 'API 可达' : '服务异常') : '状态未确认' }}
          <el-tag
            size="small"
            effect="dark"
            :type="statusCurrent && store.sseConnected ? 'success' : 'warning'"
            style="margin-left: 6px; vertical-align: middle"
          >
            {{ !statusCurrent ? 'SSE 状态未确认' : store.sseConnected ? 'SSE 已连接' : 'SSE 未连接' }}
          </el-tag>
        </div>
        <div class="kpi-sub">
          上次成功读取：{{ timeText(store.systemStatusCheckedAt) }} · SSE 连接数 {{ store.sysStatus.sseClients ?? '—' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">JVM 运行时 &amp; 时区红线</div>
        <div class="kpi-val">Java {{ store.sysStatus.javaVersion }}</div>
        <div class="kpi-sub">强制时区: {{ store.sysStatus.timezone }} · Engine v{{ store.sysStatus.engineVersion }}</div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">堆内存使用</div>
        <div class="kpi-val">{{ store.sysStatus.heapUsedMb }} / {{ store.sysStatus.heapMaxMb }} MB</div>
        <div class="kpi-sub">目标红线 &lt;= 1024 MB · Hash {{ store.sysStatus.currentConfigHash?.slice(0, 12) }}</div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">运行日志告警统计</div>
        <div class="kpi-val">
          <span :style="{ color: (logCounts.ERROR || 0) > 0 ? 'var(--apple-red)' : 'var(--apple-green)' }">
            {{ logCounts.ERROR || 0 }} ERR
          </span>
          <span style="font-size: 13px; color: var(--text-tertiary)"> / </span>
          <span style="color: var(--apple-orange)">{{ logCounts.WARN || 0 }} WARN</span>
        </div>
        <div class="kpi-sub">内存环形日志缓冲 {{ logCounts.TOTAL || 0 }} 条</div>
      </div>
    </div>

    <SystemMonitoringPanel :status="store.sysStatus" :current="statusCurrent" :manifest="store.manifest"
      :dataset-refresh-failed="store.liveDatasetRefreshFailed" />

    <!-- MAIN OPS TABS -->
    <el-card shadow="never">
      <el-tabs v-model="activeTab">
        <!-- TAB 1: RUNTIME ENV, POSTGRESQL 8-TABLE PROBE & DDL -->
        <el-tab-pane label="运行与数据库" name="env" lazy>
          <div class="grid-2">
            <el-card shadow="never" class="sub-card">
              <template #header>
                <div class="card-hdr">
                  <span class="card-hdr-title">运行时环境与卷挂载路径</span>
                  <el-button size="small" @click="refreshEnv">刷新状态</el-button>
                </div>
              </template>
              <el-descriptions v-if="store.sysStatus?.paths" :column="1" border size="small">
                <el-descriptions-item label="引擎配置文件"><code class="mono">{{ store.sysStatus.paths.engineConfig }}</code></el-descriptions-item>
                <el-descriptions-item label="指标提醒配置"><code class="mono">{{ store.sysStatus.paths.indicatorConfig }}</code></el-descriptions-item>
                <el-descriptions-item label="定时调度配置">
                  <code class="mono">{{ store.sysStatus.paths.schedulerConfig }}</code>
                  <el-button link type="primary" size="small" style="margin-left: 8px" @click="$router.push({ path: '/intel', query: { tab: 'schedule' } })">前往调度设置</el-button>
                </el-descriptions-item>
                <el-descriptions-item label="K 线数据源配置"><code class="mono">{{ store.sysStatus.paths.dataSourceConfig }}</code></el-descriptions-item>
                <el-descriptions-item label="外部接口配置"><code class="mono">{{ store.sysStatus.paths.externalSourcesConfig }}</code></el-descriptions-item>
                <el-descriptions-item label="品种规格文件"><code class="mono">{{ store.sysStatus.paths.instruments }}</code></el-descriptions-item>
                <el-descriptions-item label="AI 顾问配置"><code class="mono">{{ store.sysStatus.paths.aiConfig }}</code></el-descriptions-item>
                <el-descriptions-item label="Tick / Warmup / Output">
                  <code class="mono">{{ store.sysStatus.paths.tickDir }} | {{ store.sysStatus.paths.warmupDir }} | {{ store.sysStatus.paths.outputDir }}</code>
                </el-descriptions-item>
              </el-descriptions>
            </el-card>

            <el-card shadow="never" class="sub-card">
              <template #header>
                <div class="card-hdr">
                  <span class="card-hdr-title">PostgreSQL 16 连接探活 &amp; 数据库表记录数（{{ dbProbe?.tables?.length || 14 }} 张）</span>
                  <el-button size="small" type="primary" :loading="probingDb" @click="probeDb">立即探测连接</el-button>
                </div>
              </template>

              <div class="db-bar">
                <el-input v-model="dbForm.dbUrl" size="small" placeholder="jdbc:postgresql://postgres:5432/alpharsix_db" class="mono" style="flex: 1" />
                <el-input v-model="dbForm.dbUser" size="small" placeholder="用户名" style="width: 100px" />
                <el-input v-model="dbForm.dbPassword" size="small" type="password" show-password placeholder="密码" style="width: 115px" />
              </div>

              <el-alert
                v-if="dbProbe"
                :type="dbProbe.connected ? 'success' : 'info'"
                :title="dbProbe.message"
                :closable="false"
                show-icon
                style="margin: 10px 0"
              />

              <el-table v-if="dbProbe?.tables" :data="dbProbe.tables" size="small" stripe max-height="250">
                <el-table-column prop="table" label="核心业务表" min-width="180">
                  <template #default="{ row }"><code class="mono">{{ row.table }}</code></template>
                </el-table-column>
                <el-table-column label="表状态" width="95" align="center">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.exists ? 'success' : 'info'" effect="plain">
                      {{ row.exists ? '已建表' : '未建/未连' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="行数" width="110" align="right">
                  <template #default="{ row }"><span class="mono">{{ Number(row.rowCount || 0).toLocaleString() }}</span></template>
                </el-table-column>
              </el-table>
            </el-card>
          </div>

          <el-card shadow="never" class="sub-card" style="margin-top: 14px">
            <template #header><span class="card-hdr-title">8 张核心持久化表 DDL（sql/schema.sql）</span></template>
            <pre class="code-block" style="max-height: 290px">{{ sqlText }}</pre>
          </el-card>
        </el-tab-pane>

        <!-- TAB 2: CONFIG SNAPSHOT HISTORY & ONE-CLICK ROLLBACK -->
        <el-tab-pane label="配置快照" name="history" lazy>
          <div class="ops-bar">
            <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
              <span class="lbl">筛选配置文件:</span>
              <el-select v-model="historyKeyFilter" size="small" style="width: 195px" @change="loadConfigHistory">
                <el-option label="全部受管配置文件" value="ALL" />
                <el-option v-for="(fname, key) in managedConfigs" :key="key" :label="`${key} (${fname})`" :value="key" />
              </el-select>
              <span class="hint-text">每次在线保存配置前都会自动在 config/.history/ 留存快照，回滚前也会自动二次备份当前配置</span>
            </div>
            <el-button size="small" :loading="loadingHistory" @click="loadConfigHistory">刷新快照列表</el-button>
          </div>

          <el-table :data="snapshots" stripe size="small" max-height="440" empty-text="尚未产生配置修改快照（修改并保存任意 YAML 配置后将自动生成）">
            <el-table-column prop="configKey" label="配置域" width="125">
              <template #default="{ row }"><el-tag size="small" effect="plain">{{ row.configKey }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="fileName" label="文件名" min-width="200">
              <template #default="{ row }"><code class="mono">{{ row.fileName }}</code></template>
            </el-table-column>
            <el-table-column label="快照时间 (UTC+8)" width="155">
              <template #default="{ row }"><span class="mono">{{ formatBjt(row.lastModifiedUtcMs) }}</span></template>
            </el-table-column>
            <el-table-column prop="sha256Short" label="SHA256" width="95">
              <template #default="{ row }"><code class="mono">{{ row.sha256Short }}</code></template>
            </el-table-column>
            <el-table-column prop="reason" label="触发来源" width="115" />
            <el-table-column label="大小" width="95" align="right">
              <template #default="{ row }">{{ formatBytes(row.sizeBytes) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="170" fixed="right">
              <template #default="{ row }">
                <el-button size="small" plain @click="inspectSnapshotDiff(row.snapshotId)">查看 Diff</el-button>
                <el-button size="small" type="warning" plain @click="rollbackSnapshot(row)">回滚</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-tab-pane>

        <!-- TAB 3: LIVE IN-MEMORY LOG STREAM -->
        <el-tab-pane :label="`系统日志 (${logCounts.TOTAL || 0})`" name="logs" lazy>
          <div class="ops-bar">
            <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
              <el-select v-model="logLevel" size="small" style="width: 135px" @change="loadLogs">
                <el-option label="全部级别 (ALL)" value="ALL" />
                <el-option label="仅告警+错误 (WARN+)" value="WARN+" />
                <el-option label="仅 ERROR" value="ERROR" />
                <el-option label="仅 WARN" value="WARN" />
                <el-option label="仅 INFO" value="INFO" />
              </el-select>
              <el-input
                v-model="logKeyword"
                size="small"
                placeholder="过滤 logger / 关键字..."
                clearable
                style="width: 240px"
                @keyup.enter="loadLogs"
              />
              <el-button size="small" type="primary" plain :loading="loadingLogs" @click="loadLogs">立即刷新日志</el-button>
            </div>
            <span class="hint-text">内存环形缓冲最多 600 条，重启清空；此页签打开时每 15 秒读取。</span>
          </div>

          <el-alert v-if="logsError" :title="logsError" type="warning" :closable="false" />
          <p v-if="logsCheckedAt" class="hint-text">日志最后成功读取：{{ timeText(logsCheckedAt) }}</p>
          <div class="log-console mono">
            <div v-if="!logRows.length" class="hint-text" style="padding: 16px">暂无匹配的日志记录</div>
            <div v-for="(entry, i) in logRows" :key="i" class="log-line" :class="`lvl-${entry.level}`">
              <span class="log-ts">{{ formatBjt(entry.ts) }}</span>
              <span class="log-lvl">[{{ entry.level }}]</span>
              <span class="log-logger">{{ entry.logger }}</span>
              <span class="log-msg">{{ entry.message }}</span>
            </div>
          </div>
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- CONFIG DIFF DIALOG -->
    <el-dialog v-model="diffDialogOpen" :title="`配置快照差异对比 · ${diffData?.fileName || ''}`" width="min(860px, 94vw)">
      <div v-if="diffData">
        <el-alert
          :type="diffData.identical ? 'success' : 'warning'"
          :title="diffData.identical ? '该快照与当前磁盘配置完全一致' : `共检测到 ${diffData.changedLineCount} 行差异`"
          :closable="false"
          show-icon
          style="margin-bottom: 10px"
        />
        <el-table v-if="!diffData.identical" :data="diffData.changedLines || []" size="small" stripe max-height="360">
          <el-table-column prop="line" label="行号" width="65" />
          <el-table-column prop="snapshot" label="快照内容 (旧版本)" min-width="260">
            <template #default="{ row }"><code class="mono" style="color: var(--apple-orange)">{{ row.snapshot }}</code></template>
          </el-table-column>
          <el-table-column prop="current" label="当前生效内容" min-width="260">
            <template #default="{ row }"><code class="mono" style="color: var(--apple-blue)">{{ row.current }}</code></template>
          </el-table-column>
        </el-table>
      </div>
      <template #footer>
        <el-button @click="diffDialogOpen = false">关闭</el-button>
        <el-button
          v-if="diffData && !diffData.identical"
          type="warning"
          @click="rollbackSnapshot({ snapshotId: diffData.snapshotId, fileName: diffData.fileName })"
        >
          回滚到此快照
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, formatBjt, formatBytes } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import { usePolling } from '@/composables/usePolling';
import SystemMonitoringPanel from '@/components/SystemMonitoringPanel.vue';

interface DbProbeTableRow {
  table: string;
  exists: boolean;
  rowCount?: number;
}

interface DbProbeResult {
  connected: boolean;
  message: string;
  tables?: DbProbeTableRow[];
}

interface ConfigSnapshotItem {
  snapshotId: string;
  configKey?: string;
  fileName: string;
  lastModifiedUtcMs?: number;
  sha256Short?: string;
  reason?: string;
  sizeBytes?: number;
}

interface ConfigDiffLine {
  line: number;
  snapshot: string;
  current: string;
}

interface ConfigSnapshotDiff {
  snapshotId: string;
  fileName: string;
  identical: boolean;
  changedLineCount?: number;
  changedLines?: ConfigDiffLine[];
}

interface SystemLogEntry {
  ts: number;
  level: string;
  logger: string;
  message: string;
}

type SystemLogCounts = Record<string, number>;

function toErrorMessage(err: unknown, fallback = '操作失败'): string {
  if (err instanceof Error && err.message) return err.message;
  if (typeof err === 'object' && err !== null && 'message' in err) {
    const msg = (err as { message?: unknown }).message;
    if (typeof msg === 'string' && msg) return msg;
  }
  return fallback;
}

const store = useAlpharsixStore();
const { activeTab } = useUrlTab(['env', 'history', 'logs'] as const, 'env', (tab) => onTabChange(tab));
const sqlText = ref('加载中...');

const probingDb = ref(false);
const dbProbe = ref<DbProbeResult | null>(null);
const dbForm = reactive({ dbUrl: '', dbUser: '', dbPassword: '' });

const historyKeyFilter = ref('ALL');
const managedConfigs = ref<Record<string, string>>({});
const snapshots = ref<ConfigSnapshotItem[]>([]);
const loadingHistory = ref(false);
const diffDialogOpen = ref(false);
const diffData = ref<ConfigSnapshotDiff | null>(null);

const logLevel = ref('ALL');
const logKeyword = ref('');
const logRows = ref<SystemLogEntry[]>([]);
const liveLogCounts = ref<SystemLogCounts | null>(null);
const loadingLogs = ref(false);
const logsError = ref('');
const logsCheckedAt = ref<number | null>(null);
let logRequest = 0;
let sysLogAbort: AbortController | undefined;
const now = ref(Date.now());
const statusCurrent = computed(() => store.systemStatusState === 'REACHABLE' &&
  store.systemStatusCheckedAt != null && now.value - store.systemStatusCheckedAt <= 45000);
const timeText = (stamp: number | null) => stamp == null ? '未取得' : formatBjt(stamp);
const statusNotice = computed(() => {
  switch (store.systemStatusState) {
    case 'UNAUTHORIZED': return '无权读取系统状态，请检查登录与权限。';
    case 'UNCHECKED': return '尚未取得系统状态。';
    case 'UNREACHABLE': return store.sysStatus ? '连接失败。以下为上次成功读取的快照，不代表当前状态。' : '连接失败，尚无可用的系统状态。';
    default: return '监控快照已过期，正在等待重新读取。';
  }
});

const logCounts = computed<SystemLogCounts>(() => liveLogCounts.value || store.sysStatus?.logCounts || { INFO: 0, WARN: 0, ERROR: 0, TOTAL: 0 });

async function refreshEnv() {
  await store.refreshSystemStatus();
  try {
    const res = await apiRequest<{ sql: string }>('/system/schema');
    sqlText.value = res.sql;
  } catch {
    sqlText.value = '-- 无法加载 schema.sql';
  }
}

async function probeDb() {
  probingDb.value = true;
  try {
    dbProbe.value = await apiRequest<DbProbeResult>('/system/db-probe', 'POST', { ...dbForm });
  } catch (e: unknown) {
    ElMessage.error(`探测失败: ${toErrorMessage(e, '未知错误')}`);
  } finally {
    probingDb.value = false;
  }
}

async function loadConfigHistory() {
  loadingHistory.value = true;
  try {
    const res = await apiRequest<{ managedConfigs?: Record<string, string>; snapshots?: ConfigSnapshotItem[] }>(
      `/system/config-history?configKey=${encodeURIComponent(historyKeyFilter.value)}`
    );
    managedConfigs.value = res.managedConfigs || {};
    snapshots.value = res.snapshots || [];
  } catch (e: unknown) {
    ElMessage.error(`读取配置历史失败: ${toErrorMessage(e, '未知错误')}`);
  } finally {
    loadingHistory.value = false;
  }
}

async function inspectSnapshotDiff(snapshotId: string) {
  try {
    diffData.value = await apiRequest<ConfigSnapshotDiff>(
      `/system/config-history/diff?snapshotId=${encodeURIComponent(snapshotId)}`
    );
    diffDialogOpen.value = true;
  } catch (e: unknown) {
    ElMessage.error(`读取差异失败: ${toErrorMessage(e, '未知错误')}`);
  }
}

async function rollbackSnapshot(row: Pick<ConfigSnapshotItem, 'snapshotId' | 'fileName'>) {
  try {
    await ElMessageBox.confirm(
      `确认将 ${row.fileName} 回滚至快照 ${row.snapshotId}？（回滚前会自动备份当前配置，随时可再次恢复）`,
      '配置回滚确认',
      { type: 'warning' }
    );
    const res = await apiRequest<{ fileName: string; safetyBackupId: string }>(
      '/system/config-history/rollback',
      'POST',
      { snapshotId: row.snapshotId }
    );
    ElMessage.success(`配置 ${res.fileName} 已成功回滚（已自动留存回滚前快照 ${res.safetyBackupId}）`);
    diffDialogOpen.value = false;
    await Promise.all([loadConfigHistory(), store.refreshSystemStatus(), store.refreshAlertConfig()]);
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(`回滚失败: ${toErrorMessage(e, '未知错误')}`);
  }
}

async function loadLogs() {
  const request = ++logRequest;
  sysLogAbort?.abort();
  const abort = new AbortController();
  sysLogAbort = abort;
  const timeout = window.setTimeout(() => abort.abort(), 5000);
  loadingLogs.value = true;
  try {
    const res = await apiRequest<{ counts?: SystemLogCounts; logs?: SystemLogEntry[] }>(
      `/system/logs?level=${encodeURIComponent(logLevel.value)}&keyword=${encodeURIComponent(logKeyword.value)}&limit=250`,
      'GET', undefined, undefined, abort.signal
    );
    if (request !== logRequest) return;
    liveLogCounts.value = res.counts || null;
    logRows.value = res.logs || [];
    logsError.value = '';
    logsCheckedAt.value = Date.now();
  } catch (e: unknown) {
    if (request !== logRequest) return;
    const status = (e as { status?: number } | null)?.status;
    if (status === 401 || status === 403) {
      liveLogCounts.value = null;
      logRows.value = [];
      logsCheckedAt.value = null;
      logsError.value = '无权读取系统日志。';
    } else {
      logsError.value = logsCheckedAt.value ? '日志刷新失败，当前为上次读取的记录。' : '日志读取失败。';
    }
  } finally {
    window.clearTimeout(timeout);
    if (request === logRequest) loadingLogs.value = false;
  }
}

function onTabChange(name: 'env' | 'history' | 'logs') {
  if (name === 'history') void loadConfigHistory();
  if (name === 'logs') void loadLogs();
}

async function refreshVisibleMonitoring() {
  if (document.visibilityState === 'hidden') return;
  now.value = Date.now();
  await Promise.all([store.refreshSystemStatus(), activeTab.value === 'logs' && !loadingLogs.value ? loadLogs() : undefined]);
  now.value = Date.now();
}
const onVisibility = () => { void refreshVisibleMonitoring(); };
onMounted(() => {
  document.addEventListener('visibilitychange', onVisibility);
  void refreshEnv();
  onTabChange(activeTab.value);
});
usePolling(refreshVisibleMonitoring, 15000, { immediate: false });
onUnmounted(() => {
  document.removeEventListener('visibilitychange', onVisibility);
  logRequest++;
  sysLogAbort?.abort();
});
</script>

<style scoped>
.grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(460px, 100%), 1fr)); gap: 14px; }
.sub-card { background: var(--bg-subtle) !important; }
.db-bar { display: flex; gap: 8px; flex-wrap: wrap; }
.ops-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 12px; }
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.hint-text { font-size: 12px; color: var(--text-tertiary); }
.log-console {
  background: var(--bg-code);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 10px 12px;
  max-height: 480px;
  overflow-y: auto;
  font-size: 11.5px;
  line-height: 1.55;
}
.log-line { display: flex; gap: 8px; padding: 2px 0; border-bottom: 1px dashed rgba(128, 128, 128, 0.12); word-break: break-all; }
.log-ts { color: var(--text-tertiary); white-space: nowrap; }
.log-lvl { font-weight: 700; min-width: 52px; }
.log-logger { color: var(--apple-blue); min-width: 160px; white-space: nowrap; }
.log-msg { color: var(--text-primary); white-space: pre-wrap; }
.lvl-WARN .log-lvl { color: var(--apple-orange); }
.lvl-ERROR .log-lvl, .lvl-ERROR .log-msg { color: var(--apple-red); }
</style>
