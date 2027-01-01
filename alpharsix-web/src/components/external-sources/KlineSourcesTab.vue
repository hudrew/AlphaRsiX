<template>
  <div class="page-section">
    <!-- STALE MARKET DATA BANNER -->
    <el-alert
      v-if="dsState?.freshness?.stale"
      type="error"
      show-icon
      :closable="false"
      :title="`行情源陈旧保护已触发：${dsState.freshness.reason}`"
      :description="`当前活跃源: ${dsState.freshness.activeSourceId} (${dsState.freshness.activeSourceType}) · 数据滞后: ${dsState.freshness.dataAgeSec ?? '--'}s（阈值 ${dsState.freshness.maxStaleSec}s）。MT5 AUTO_ALPHARSIX 策略将自动降级为只平不开 (PAUSE_NEW)，待高优先级在线源恢复后自动回切。`"
      style="margin-bottom: 12px"
    />

    <!-- TOP KPI & AUTO-SWITCH SUMMARY BAR -->
    <div class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">当前活跃 K 线数据源</div>
        <div class="kpi-val" style="font-size: 16px; color: var(--apple-blue)">
          {{ activeSource?.name || '--' }}
        </div>
        <div class="kpi-sub mono">
          {{ activeSource?.id || '--' }} · {{ activeSource?.type || '--' }}
          <span v-if="activeSource?.latencyMs != null"> · {{ activeSource.latencyMs }}ms</span>
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">数据源健康总览</div>
        <div class="kpi-val">
          <span style="color: var(--apple-green)">{{ healthyCount }}</span>
          <span style="font-size: 13px; color: var(--text-tertiary)"> / {{ enabledCount }} 已启用 (共 {{ sources.length }})</span>
        </div>
        <div class="kpi-sub">
          异常源: <b :style="{ color: unhealthyCount > 0 ? 'var(--apple-red)' : 'var(--text-tertiary)' }">{{ unhealthyCount }}</b> ·
          最近排查: {{ lastCheckText }}
        </div>
      </div>

      <div class="kpi-box kpi-highlight">
        <div class="kpi-label">异常自动切换开关 (Auto-Failover)</div>
        <div class="kpi-switch-row">
          <el-switch
            :model-value="Boolean(dsState?.autoSwitchEnabled)"
            size="large"
            active-text="已开启"
            inactive-text="已关闭"
            @change="(v: string | number | boolean) => onToggleAutoSwitch(Boolean(v))"
          />
        </div>
        <div class="kpi-sub">
          {{ dsState?.autoSwitchEnabled
            ? `主源连续失败 ${dsState?.failureThreshold ?? 2} 次或同步失败时自动切至高优先级健康源`
            : '已关闭自动切换，仅记录健康告警，需手动切换' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">定时自动健康排查 (Quartz)</div>
        <div class="kpi-val" style="font-size: 16px">
          <el-tag
            :type="dsState?.autoHealthCheckEnabled ? 'success' : 'info'"
            effect="dark"
            size="small"
          >
            {{ dsState?.autoHealthCheckEnabled ? `每 ${dsState?.healthCheckIntervalSec}s 自动排查` : '定时排查已暂停' }}
          </el-tag>
        </div>
        <div class="kpi-sub mono">
          基准品种: {{ dsState?.healthCheckSymbol || 'XAUUSD' }} ·
          已执行 {{ healthSched?.totalRuns ?? 0 }} 次
        </div>
      </div>
    </div>

    <!-- HEALTH CHECK & AUTO-SWITCH POLICY CARD -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">自动排查与故障切换策略（config/kline-datasources.yaml）</span>
          <div style="display: flex; gap: 8px">
            <el-button
              size="small"
              type="warning"
              plain
              :loading="store.checkingDataSources"
              @click="runFullHealthCheck"
            >
              仅检查，不切源
            </el-button>
            <el-button
              size="small"
              type="primary"
              :loading="savingPolicy"
              @click="savePolicy"
            >
              保存策略并热生效
            </el-button>
          </div>
        </div>
      </template>

      <div class="policy-grid">
        <div class="policy-item">
          <div class="policy-lbl">异常自动切换开关</div>
          <el-switch
            v-model="policyForm.autoSwitchEnabled"
            active-text="启用自动切换"
            inactive-text="仅手动切换"
          />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">主源恢复自动回切 (Auto-Failback)</div>
          <el-switch
            v-model="policyForm.autoFailbackEnabled"
            active-text="自动回切主源"
            inactive-text="保持当前源"
          />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">后台定时自动排查</div>
          <el-switch
            v-model="policyForm.autoHealthCheckEnabled"
            active-text="开启定时排查"
            inactive-text="关闭定时排查"
          />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">逐品种精准兜底</div>
          <el-switch
            v-model="policyForm.perSymbolFallbackEnabled"
            active-text="缺失品种借道备源"
            inactive-text="关闭"
          />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">排查间隔 (秒)</div>
          <el-input-number v-model="policyForm.healthCheckIntervalSec" :min="10" :max="3600" :step="10" size="small" style="width: 100%" />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">触发切换连续失败次数</div>
          <el-input-number v-model="policyForm.failureThreshold" :min="1" :max="10" :step="1" size="small" style="width: 100%" />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">自动回切连续健康次数</div>
          <el-input-number v-model="policyForm.recoveryThreshold" :min="1" :max="20" :step="1" size="small" style="width: 100%" />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">最大行情滞后阈值 (秒, 0=关闭)</div>
          <el-input-number v-model="policyForm.maxStaleSec" :min="0" :max="86400" :step="60" size="small" style="width: 100%" />
        </div>
        <div class="policy-item">
          <div class="policy-lbl">健康探测基准品种</div>
          <el-select v-model="policyForm.healthCheckSymbol" size="small" style="width: 100%">
            <el-option v-for="sym in symbolOptions" :key="sym" :label="sym" :value="sym" />
          </el-select>
        </div>
      </div>
    </el-card>

    <!-- K-LINE DATA SOURCES TABLE -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
            <span class="card-hdr-title">K 线数据源列表与实时切换控制</span>
            <el-checkbox v-model="syncOnSwitch" size="small">
              实时切换后立即拉取并刷新全周期 K 线（含 H1/H4/D1 预热对齐）
            </el-checkbox>
          </div>
          <div style="display: flex; gap: 8px">
            <el-button size="small" @click="loadAll">刷新状态</el-button>
            <el-button size="small" type="success" :loading="store.syncingLive" @click="store.syncFreeApiNow()">
              用当前活跃源同步
            </el-button>
            <el-button size="small" type="primary" @click="openCreateDialog">+ 新增数据源</el-button>
          </div>
        </div>
      </template>

      <el-table :data="sources" stripe size="small" row-key="id">
        <el-table-column prop="priority" label="优先级" width="76" align="center">
          <template #default="{ row }">
            <el-tag size="small" effect="dark" :type="row.priority <= 2 ? 'primary' : 'info'" class="mono">
              P{{ row.priority }}
            </el-tag>
          </template>
        </el-table-column>

        <el-table-column label="数据源名称 / ID" min-width="220">
          <template #default="{ row }">
            <div class="src-name-cell">
              <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <b>{{ row.name }}</b>
                <el-tag v-if="row.active" size="small" type="success" effect="dark">当前活跃</el-tag>
              </div>
              <div class="src-sub mono">{{ row.id }}</div>
              <div v-if="row.description" class="src-desc">{{ row.description }}</div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="适配器 / 路由" width="155">
          <template #default="{ row }">
            <div style="display: flex; flex-direction: column; gap: 4px; align-items: flex-start">
              <el-tag size="small" effect="plain">{{ row.type }}</el-tag>
              <el-tag
                size="small"
                effect="plain"
                :type="row.proxyPolicy === 'DIRECT' ? 'success' : (row.proxyPolicy === 'PROXY' ? 'warning' : 'info')"
              >
                {{ proxyPolicyLabel(row.proxyPolicy) }}
              </el-tag>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="接口地址 / 密钥" min-width="210">
          <template #default="{ row }">
            <div class="mono" style="font-size: 11px; color: var(--text-secondary); word-break: break-all">
              {{ row.baseUrl || (row.type === 'MT5_LOCAL' ? '(本机 /api/kline/mt5-ingest 推流)' : '(本地 /data/ticks 目录)') }}
            </div>
            <div style="margin-top: 3px; display: flex; align-items: center; gap: 6px">
              <el-tag v-if="row.apiKeyConfigured" size="small" type="success" effect="plain">
                Key: {{ row.maskedApiKey }}
              </el-tag>
              <el-tag v-else-if="row.apiKeyEnv" size="small" type="warning" effect="plain">
                需 Key / {{ row.apiKeyEnv }}
              </el-tag>
              <span v-else style="font-size: 11px; color: var(--text-tertiary)">免 Key · 超时 {{ row.timeoutSec }}s</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="健康状态" width="175">
          <template #default="{ row }">
            <div style="display: flex; align-items: center; gap: 6px">
              <el-tag size="small" effect="dark" :type="healthTagType(row.health?.status)">
                {{ healthLabel(row.health?.status) }}
              </el-tag>
              <span v-if="row.health?.consecutiveFailures > 0" class="fail-badge mono">
                连败 {{ row.health.consecutiveFailures }}
              </span>
            </div>
            <div v-if="row.health?.lastError" class="err-line" :title="row.health.lastError">
              {{ row.health.lastError }}
            </div>
            <div v-else-if="row.health?.lastMessage" class="ok-line" :title="row.health.lastMessage">
              {{ row.health.lastMessage }}
            </div>
          </template>
        </el-table-column>

        <el-table-column label="延迟 / 探测快照" width="165">
          <template #default="{ row }">
            <div class="mono" style="font-size: 12px">
              <span v-if="row.health?.latencyMs != null" :style="{ color: row.health.latencyMs > 3000 ? 'var(--apple-orange)' : 'var(--apple-green)' }">
                {{ row.health.latencyMs }} ms
              </span>
              <span v-else style="color: var(--text-tertiary)">--</span>
              <span v-if="row.health?.lastClose != null" style="margin-left: 6px; color: var(--text-primary)">
                @ {{ row.health.lastClose }}
              </span>
            </div>
            <div class="mono" style="font-size: 10.5px; color: var(--text-tertiary)">
              {{ row.health?.lastCheckedUtcMs ? formatBjt(row.health.lastCheckedUtcMs) + ' BJT' : '尚未探测' }}
              <span v-if="row.health?.barAgeSec != null" :style="{ color: row.health.stale ? 'var(--apple-red)' : 'var(--text-tertiary)' }">
                · 滞后 {{ row.health.barAgeSec }}s
              </span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="启用" width="70" align="center">
          <template #default="{ row }">
            <el-switch
              :model-value="row.enabled"
              size="small"
              :disabled="row.active && enabledCount <= 1"
              @change="(v: string | number | boolean) => toggleSourceEnabled(row, Boolean(v))"
            />
          </template>
        </el-table-column>

        <el-table-column label="操作" width="250" fixed="right">
          <template #default="{ row }">
            <div style="display: flex; gap: 6px; flex-wrap: nowrap">
              <el-button
                v-if="!row.active"
                size="small"
                type="primary"
                :disabled="!row.enabled"
                :loading="store.switchingDataSource"
                @click="onSwitchSource(row.id)"
              >
                实时切换
              </el-button>
              <el-tag v-else size="small" type="success" effect="plain" style="height: 24px; line-height: 22px">
                使用中
              </el-tag>
              <el-button
                size="small"
                :loading="testingId === row.id"
                @click="testSingleSource(row.id)"
              >
                探测
              </el-button>
              <el-button size="small" @click="openEditDialog(row)">编辑</el-button>
              <el-button
                size="small"
                type="danger"
                plain
                :disabled="row.active || sources.length <= 1"
                @click="deleteSource(row)"
              >
                删除
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- SWITCH & FAILOVER AUDIT HISTORY -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">数据源实时切换与自动故障转移记录</span>
          <span style="font-size: 12px; color: var(--text-tertiary)">保留最近 50 条手动切换与自动排查/同步切换审计日志</span>
        </div>
      </template>

      <el-table
        :data="switchHistory"
        stripe
        size="small"
        max-height="260"
        empty-text="暂无切换记录（手动实时切换或自动故障转移后将在此记录明细）"
      >
        <el-table-column label="时间 (BJT)" width="150">
          <template #default="{ row }"><code class="mono">{{ formatBjt(row.timestampUtcMs) }}</code></template>
        </el-table-column>
        <el-table-column label="切换路径" width="250">
          <template #default="{ row }">
            <code class="mono">{{ row.fromSourceId }}</code>
            <span style="margin: 0 6px; color: var(--apple-blue)">→</span>
            <code class="mono" style="color: var(--apple-green); font-weight: 700">{{ row.toSourceId }}</code>
          </template>
        </el-table-column>
        <el-table-column label="触发方式" width="145">
          <template #default="{ row }">
            <el-tag
              size="small"
              effect="dark"
              :type="row.mode === 'MANUAL' ? 'primary' : (row.mode === 'AUTO_FAILBACK' ? 'success' : 'warning')"
            >
              {{ modeLabel(row.mode) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="reason" label="切换原因说明" min-width="260" />
      </el-table>
    </el-card>

    <!-- CREATE / EDIT DATA SOURCE DIALOG -->
    <el-dialog
      v-model="dialogOpen"
      :title="editMode ? `编辑 K 线数据源: ${form.id}` : '新增 K 线数据源'"
      width="620px"
    >
      <el-form :model="form" label-position="top" size="small">
        <div class="form-row-2">
          <el-form-item label="数据源 ID（唯一标识，如 custom-mt5）" required>
            <el-input v-model="form.id" :disabled="editMode" placeholder="小写字母/数字/连字符" />
          </el-form-item>
          <el-form-item label="显示名称" required>
            <el-input v-model="form.name" placeholder="例如：自建 MT5 K线网关" />
          </el-form-item>
          <el-form-item label="适配器类型" required>
            <el-select v-model="form.type" style="width: 100%" @change="onTypeChanged">
              <el-option
                v-for="t in supportedTypes"
                :key="t.type"
                :label="`${t.label} (${t.type})`"
                :value="t.type"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="故障切换优先级（数字越小越优先）">
            <el-input-number v-model="form.priority" :min="1" :max="999" style="width: 100%" />
          </el-form-item>
        </div>

        <div v-if="selectedTypeHint" class="type-hint">
          {{ selectedTypeHint }}
        </div>

        <el-form-item v-if="form.type !== 'LOCAL_CSV' && form.type !== 'MT5_LOCAL'" label="Base URL / 接口地址" required>
          <el-input
            v-model="form.baseUrl"
            placeholder="https://... 或支持占位符 {symbol} {interval} {limit}"
          />
        </el-form-item>

        <div class="form-row-2">
          <el-form-item label="网络路由策略 (proxyPolicy)">
            <el-select v-model="form.proxyPolicy" style="width: 100%">
              <el-option label="DIRECT（强制国内/本地直连，绕过代理）" value="DIRECT" />
              <el-option label="PROXY（海外源强制走代理池）" value="PROXY" />
              <el-option label="AUTO（按全局代理与 NO_PROXY 决定）" value="AUTO" />
            </el-select>
          </el-form-item>
          <el-form-item label="请求超时 (秒)">
            <el-input-number v-model="form.timeoutSec" :min="2" :max="60" style="width: 100%" />
          </el-form-item>
          <el-form-item label="API Key / Bearer Token（留空保持原值）">
            <el-input
              v-model="form.apiKey"
              type="password"
              show-password
              :placeholder="editMode && form.apiKeyConfigured ? `已配置 (${form.maskedApiKey})，留空则不修改` : '可选'"
            />
          </el-form-item>
          <el-form-item label="环境变量兜底名（如 TWELVEDATA_API_KEY）">
            <el-input v-model="form.apiKeyEnv" placeholder="可选，容器环境变量名" />
          </el-form-item>
          <el-form-item label="启用状态">
            <div style="display: flex; align-items: center; gap: 14px; padding-top: 4px">
              <el-switch v-model="form.enabled" active-text="启用" inactive-text="禁用" />
              <el-checkbox v-if="editMode && form.apiKeyConfigured" v-model="form.clearApiKey">清空已保存 Key</el-checkbox>
            </div>
          </el-form-item>
        </div>

        <el-form-item label="备注说明">
          <el-input v-model="form.description" placeholder="说明该数据源的覆盖品种、限频规则或用途" />
        </el-form-item>

        <el-form-item label="自定义品种代码映射（每行一条：标准品种=上游代码，如 XAUUSD=PAXGUSDT）">
          <el-input
            v-model="form.symbolOverridesText"
            type="textarea"
            :rows="3"
            placeholder="XAUUSD=GC=F&#10;EURUSD=EUR/USD"
            class="mono"
          />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="dialogOpen = false">取消</el-button>
        <el-button type="primary" :loading="savingSource" @click="saveSource">保存数据源</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, watch } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { apiRequest, formatBjt } from '@/api/client';
import { healthTagType, healthLabel } from '@/utils/healthStatus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import type { DataSourceItem, DataSourcesState } from '@/types/alpharsix';

interface SwitchHistoryItem {
  timestampUtcMs: number;
  fromSourceId: string;
  toSourceId: string;
  mode?: string;
  reason?: string;
}

interface SupportedSourceType {
  type: string;
  label: string;
  hint?: string;
  defaultBaseUrl?: string;
}

interface KlineTestResult {
  ok?: boolean;
  name?: string;
  latencyMs?: number;
  message?: string;
}

function getErrMsg(e: unknown): string {
  return e instanceof Error ? e.message : String(e || '');
}

const store = useAlpharsixStore();

const syncOnSwitch = ref(true);
const savingPolicy = ref(false);
const savingSource = ref(false);
const testingId = ref('');
const dialogOpen = ref(false);
const editMode = ref(false);

const policyForm = reactive({
  autoSwitchEnabled: true,
  autoFailbackEnabled: true,
  autoHealthCheckEnabled: true,
  perSymbolFallbackEnabled: true,
  healthCheckIntervalSec: 60,
  failureThreshold: 2,
  recoveryThreshold: 3,
  maxStaleSec: 300,
  healthCheckSymbol: 'XAUUSD'
});

const form = reactive({
  id: '',
  name: '',
  type: 'EASTMONEY',
  enabled: true,
  priority: 10,
  baseUrl: 'https://push2his.eastmoney.com',
  apiKey: '',
  apiKeyEnv: '',
  apiKeyConfigured: false,
  maskedApiKey: '',
  clearApiKey: false,
  timeoutSec: 12,
  proxyPolicy: 'DIRECT',
  description: '',
  symbolOverridesText: ''
});

const dsState = computed(() => store.dataSourcesState);
const sources = computed<DataSourceItem[]>(() => dsState.value?.sources || []);
const activeSource = computed(() => dsState.value?.activeSource || null);
const switchHistory = computed<SwitchHistoryItem[]>(() => (dsState.value?.switchHistory as SwitchHistoryItem[] | undefined) || []);
const supportedTypes = computed<SupportedSourceType[]>(() => (dsState.value?.supportedTypes as SupportedSourceType[] | undefined) || []);
const healthSched = computed(() => (dsState.value?.healthCheckScheduler as { totalRuns?: number } | null | undefined) || null);

const enabledCount = computed(() => sources.value.filter((s) => s.enabled).length);
const healthyCount = computed(() => sources.value.filter((s) => s.enabled && s.health?.status === 'HEALTHY').length);
const unhealthyCount = computed(() =>
  sources.value.filter((s) => s.enabled && ['UNHEALTHY', 'DEGRADED', 'STALE'].includes(String(s.health?.status || ''))).length
);
const lastCheckText = computed(() => {
  const ms = dsState.value?.lastFullHealthCheckUtcMs;
  return typeof ms === 'number' && ms > 0 ? `${formatBjt(ms)} BJT` : '尚未全量排查';
});

const symbolOptions = computed(() => {
  const list = store.instruments.map((i) => i.symbol);
  return list.length > 0 ? list : ['XAUUSD', 'XAGUSD', 'EURUSD', 'GBPUSD', 'USDJPY', 'GBPJPY'];
});

const selectedTypeHint = computed(() => {
  const meta = supportedTypes.value.find((t) => t.type === form.type);
  return meta ? meta.hint : '';
});

function syncPolicyFromState(st: DataSourcesState | null | undefined) {
  if (!st) return;
  policyForm.autoSwitchEnabled = Boolean(st.autoSwitchEnabled);
  policyForm.autoFailbackEnabled = st.autoFailbackEnabled !== undefined ? Boolean(st.autoFailbackEnabled) : true;
  policyForm.autoHealthCheckEnabled = Boolean(st.autoHealthCheckEnabled);
  policyForm.perSymbolFallbackEnabled = st.perSymbolFallbackEnabled !== undefined ? Boolean(st.perSymbolFallbackEnabled) : true;
  policyForm.healthCheckIntervalSec = Number(st.healthCheckIntervalSec || 60);
  policyForm.failureThreshold = Number(st.failureThreshold || 2);
  policyForm.recoveryThreshold = Number(st.recoveryThreshold || 3);
  policyForm.maxStaleSec = st.maxStaleSec !== undefined ? Number(st.maxStaleSec) : 300;
  policyForm.healthCheckSymbol = String(st.healthCheckSymbol || 'XAUUSD');
}

watch(dsState, (st) => syncPolicyFromState(st), { immediate: true });

async function loadAll() {
  await store.refreshDataSources();
  await store.refreshSystemStatus();
}

async function onToggleAutoSwitch(val: boolean) {
  await store.toggleAutoSwitch(val);
}

async function savePolicy() {
  savingPolicy.value = true;
  try {
    const res = await apiRequest('/datasources/settings', 'PUT', {
      autoSwitchEnabled: policyForm.autoSwitchEnabled,
      autoFailbackEnabled: policyForm.autoFailbackEnabled,
      autoHealthCheckEnabled: policyForm.autoHealthCheckEnabled,
      perSymbolFallbackEnabled: policyForm.perSymbolFallbackEnabled,
      healthCheckIntervalSec: policyForm.healthCheckIntervalSec,
      failureThreshold: policyForm.failureThreshold,
      recoveryThreshold: policyForm.recoveryThreshold,
      maxStaleSec: policyForm.maxStaleSec,
      healthCheckSymbol: policyForm.healthCheckSymbol
    });
    store.dataSourcesState = res as DataSourcesState;
    await store.refreshSystemStatus();
    ElMessage.success('自动排查与故障切换策略已保存并热生效');
  } catch (e: unknown) {
    ElMessage.error(`保存策略失败: ${getErrMsg(e)}`);
  } finally {
    savingPolicy.value = false;
  }
}

async function runFullHealthCheck() {
  await store.runDataSourcesHealthCheck(false);
}

async function onSwitchSource(sourceId: string) {
  await store.switchDataSource(sourceId, syncOnSwitch.value);
}

async function testSingleSource(sourceId: string) {
  testingId.value = sourceId;
  try {
    const res = await apiRequest<KlineTestResult>(`/datasources/${encodeURIComponent(sourceId)}/test`, 'POST');
    await store.refreshDataSources();
    if (res.ok) {
      ElMessage.success(`[${res.name}] 探测正常 · ${res.latencyMs}ms · ${res.message}`);
    } else {
      ElMessage.warning(`[${res.name}] 探测异常 (${res.latencyMs}ms): ${res.message}`);
    }
  } catch (e: unknown) {
    ElMessage.error(`探测失败: ${getErrMsg(e)}`);
  } finally {
    testingId.value = '';
  }
}

async function toggleSourceEnabled(row: DataSourceItem, enabled: boolean) {
  try {
    const res = await apiRequest<DataSourcesState>(`/datasources/${encodeURIComponent(row.id)}`, 'PUT', {
      id: row.id,
      name: row.name,
      type: row.type,
      enabled,
      priority: row.priority,
      baseUrl: row.baseUrl,
      apiKey: '',
      apiKeyEnv: row.apiKeyEnv,
      timeoutSec: row.timeoutSec,
      proxyPolicy: row.proxyPolicy || 'AUTO',
      description: row.description,
      symbolOverrides: row.symbolOverrides || {}
    });
    store.dataSourcesState = res;
    await store.refreshSystemStatus();
    ElMessage.success(`已${enabled ? '启用' : '禁用'}数据源 ${row.name}`);
  } catch (e: unknown) {
    ElMessage.error(`更新状态失败: ${getErrMsg(e)}`);
  }
}

function openCreateDialog() {
  editMode.value = false;
  form.id = '';
  form.name = '';
  form.type = 'CUSTOM_HTTP';
  form.enabled = true;
  form.priority = 10;
  const meta = supportedTypes.value.find((t) => t.type === 'CUSTOM_HTTP');
  form.baseUrl = meta?.defaultBaseUrl || '';
  form.apiKey = '';
  form.apiKeyEnv = '';
  form.apiKeyConfigured = false;
  form.maskedApiKey = '';
  form.clearApiKey = false;
  form.timeoutSec = 12;
  form.proxyPolicy = 'AUTO';
  form.description = '';
  form.symbolOverridesText = '';
  dialogOpen.value = true;
}

function openEditDialog(row: DataSourceItem) {
  editMode.value = true;
  form.id = row.id;
  form.name = row.name;
  form.type = row.type;
  form.enabled = Boolean(row.enabled);
  form.priority = Number(row.priority || 10);
  form.baseUrl = String(row.baseUrl || '');
  form.apiKey = '';
  form.apiKeyEnv = String(row.apiKeyEnv || '');
  form.apiKeyConfigured = Boolean(row.apiKeyConfigured);
  form.maskedApiKey = String(row.maskedApiKey || '');
  form.clearApiKey = false;
  form.timeoutSec = Number(row.timeoutSec || 12);
  form.proxyPolicy = String(row.proxyPolicy || 'AUTO');
  form.description = String(row.description || '');
  const ov = (row.symbolOverrides as Record<string, string> | undefined) || {};
  form.symbolOverridesText = Object.entries(ov)
    .map(([k, v]) => `${k}=${v}`)
    .join('\n');
  dialogOpen.value = true;
}

function onTypeChanged(newType: string) {
  if (!editMode.value) {
    const meta = supportedTypes.value.find((t) => t.type === newType);
    if (meta) {
      form.baseUrl = meta.defaultBaseUrl || '';
    }
    form.proxyPolicy = ['EASTMONEY', 'SINA_FX', 'MT5_LOCAL', 'LOCAL_CSV'].includes(newType) ? 'DIRECT' : 'PROXY';
  }
}

function parseOverrides(text: string): Record<string, string> {
  const map: Record<string, string> = {};
  for (const rawLine of (text || '').split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith('#')) continue;
    const eq = line.indexOf('=');
    if (eq > 0) {
      const k = line.slice(0, eq).trim().toUpperCase();
      const v = line.slice(eq + 1).trim();
      if (k && v) map[k] = v;
    }
  }
  return map;
}

async function saveSource() {
  if (!form.id.trim()) {
    ElMessage.warning('请填写数据源 ID');
    return;
  }
  savingSource.value = true;
  try {
    const payload = {
      id: form.id.trim().toLowerCase(),
      name: form.name.trim() || form.id.trim(),
      type: form.type,
      enabled: form.enabled,
      priority: form.priority,
      baseUrl: (form.type === 'LOCAL_CSV' || form.type === 'MT5_LOCAL') ? '' : form.baseUrl.trim(),
      apiKey: form.apiKey.trim(),
      apiKeyEnv: form.apiKeyEnv.trim(),
      clearApiKey: form.clearApiKey,
      timeoutSec: form.timeoutSec,
      proxyPolicy: form.proxyPolicy,
      description: form.description.trim(),
      symbolOverrides: parseOverrides(form.symbolOverridesText)
    };
    const res = editMode.value
      ? await apiRequest<DataSourcesState>(`/datasources/${encodeURIComponent(payload.id)}`, 'PUT', payload)
      : await apiRequest<DataSourcesState>('/datasources', 'POST', payload);
    store.dataSourcesState = res;
    await store.refreshSystemStatus();
    dialogOpen.value = false;
    ElMessage.success(editMode.value ? `已更新数据源 ${payload.name}` : `已新增数据源 ${payload.name}`);
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${getErrMsg(e)}`);
  } finally {
    savingSource.value = false;
  }
}

async function deleteSource(row: DataSourceItem) {
  try {
    await ElMessageBox.confirm(`确认删除 K 线数据源「${row.name} (${row.id})」？`, '删除确认', { type: 'warning' });
    const res = await apiRequest<DataSourcesState>(`/datasources/${encodeURIComponent(row.id)}`, 'DELETE');
    store.dataSourcesState = res;
    await store.refreshSystemStatus();
    ElMessage.success(`已删除数据源 ${row.name}`);
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(getErrMsg(e) || '删除失败');
  }
}

function proxyPolicyLabel(policy?: string) {
  switch (String(policy || 'AUTO').toUpperCase()) {
    case 'DIRECT': return '国内/本地直连';
    case 'PROXY': return '走代理池';
    default: return '自动路由';
  }
}

function modeLabel(mode?: string) {
  switch (String(mode || '').toUpperCase()) {
    case 'MANUAL': return '手动实时切换';
    case 'AUTO_HEALTH_CHECK': return '自动排查切换';
    case 'AUTO_SYNC_FAILOVER': return '同步故障切换';
    case 'AUTO_FAILBACK': return '自动回切主源';
    default: return mode || '切换';
  }
}

onMounted(loadAll);
</script>

<style scoped>
.kpi-highlight {
  border-color: var(--tint-blue-border);
  background: linear-gradient(135deg, var(--bg-card), var(--tint-blue));
}
.kpi-switch-row {
  margin: 4px 0;
}
.policy-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(185px, 1fr));
  gap: 14px;
  align-items: end;
}
.policy-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.policy-lbl {
  font-size: 12px;
  color: var(--text-secondary);
}
.src-name-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.src-sub {
  font-size: 11px;
  color: var(--text-tertiary);
}
.src-desc {
  font-size: 11px;
  color: var(--text-secondary);
}
.fail-badge {
  font-size: 10.5px;
  color: var(--apple-red);
  background: var(--tint-red);
  padding: 1px 6px;
  border-radius: 5px;
}
.err-line {
  font-size: 11px;
  color: var(--apple-red);
  margin-top: 3px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 165px;
}
.ok-line {
  font-size: 11px;
  color: var(--text-tertiary);
  margin-top: 3px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 165px;
}
.form-row-2 {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.type-hint {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-left: 3px solid var(--apple-blue);
  border-radius: 9px;
  padding: 8px 11px;
  font-size: 11.5px;
  color: var(--text-secondary);
  margin-bottom: 12px;
}
</style>
