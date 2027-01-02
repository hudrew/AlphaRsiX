<template>
  <div class="page-section" :class="{ 'news-config-view': activeTab === 'news' }">
    <!-- TOP UNIFIED HEALTH BANNER -->
    <el-card shadow="never" class="hub-banner">
      <div class="hub-banner-top">
        <div>
          <div class="hub-title">数据与通道中心</div>
          <div class="hub-sub">
            集中管理 K 线行情、跨资产宏观、财经日历、AI 大模型、多通道 Webhook 及全局出网代理 ·
            敏感密钥物理隔离存储于 <code class="mono">external-secrets.local.yaml</code>
          </div>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <el-button size="small" :disabled="fullChecking" @click="loadOverview">刷新全量状态</el-button>
          <el-button size="small" type="primary" :loading="fullChecking" @click="runFullCheck(false)">
            仅检查，不切源
          </el-button>
          <el-button size="small" :disabled="fullChecking" @click="runFullCheck(true)">
            检查并允许切源
          </el-button>
        </div>
      </div>

      <div class="domain-cards">
        <div class="domain-card" :class="{ active: activeTab === 'kline' }" @click="activeTab = 'kline'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="dotClass(overview?.kline?.activeSource?.status)" />
            <span class="dc-name">K 线数据源</span>
            <el-tag v-if="overview?.kline?.autoSwitchEnabled" size="small" type="primary" effect="plain">自动切</el-tag>
          </div>
          <div class="dc-val">{{ overview?.kline?.activeSource?.name || '--' }}</div>
          <div class="dc-meta mono">
            {{ healthText(overview?.kline?.activeSource?.status) }}
            <span v-if="overview?.kline?.activeSource?.latencyMs != null"> · {{ overview.kline.activeSource.latencyMs }}ms</span>
          </div>
        </div>

        <div class="domain-card" :class="{ active: activeTab === 'macro-cal' }" @click="activeTab = 'macro-cal'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="dotClass(activeMacroSource?.health?.status)" />
            <span class="dc-name">宏观与日历源</span>
            <el-tag v-if="overview?.macro?.autoSwitchEnabled || overview?.calendar?.autoSwitchEnabled" size="small" type="primary" effect="plain">自动切</el-tag>
          </div>
          <div class="dc-val">{{ activeMacroSource?.name || activeCalendarSource?.name || '--' }}</div>
          <div class="dc-meta mono">
            宏观 {{ macroSources.length }} 个 · 日历 {{ calendarSources.length }} 个
          </div>
        </div>

        <div class="domain-card" @click="router.push({ path: '/ai-center', query: { tab: 'models' } })">
          <div class="dc-hdr">
            <span class="dc-dot" :class="overview?.ai?.mode === 'off' ? 'dot-DISABLED' : 'dot-HEALTHY'" />
            <span class="dc-name">AI 大模型接口 (前往中心 →)</span>
            <el-tag size="small" effect="dark" :type="overview?.ai?.mode === 'live' ? 'success' : 'info'">
              {{ overview?.ai?.mode || 'mock' }}
            </el-tag>
          </div>
          <div class="dc-val">{{ overview?.ai?.activeModelId || '--' }}</div>
          <div class="dc-meta mono">
            单一真源管理 · {{ aiModels.length }} 个模型档案
          </div>
        </div>

        <div class="domain-card" :class="{ active: activeTab === 'webhooks' }" @click="activeTab = 'webhooks'">
          <div class="dc-hdr">
            <span class="dc-dot" :class="enabledWebhookCount > 0 ? 'dot-HEALTHY' : 'dot-UNKNOWN'" />
            <span class="dc-name">Webhook 通道</span>
            <el-tag size="small" effect="plain" type="info">{{ enabledWebhookCount }}/{{ webhookChannels.length }}</el-tag>
          </div>
          <div class="dc-val">{{ enabledWebhookCount }} 个通道已启用</div>
          <div class="dc-meta mono">多渠道告警 / 简报 / 切换推送</div>
        </div>

        <div class="domain-card" :class="{ active: activeTab === 'proxy' }" @click="activeTab = 'proxy'">
          <div class="dc-hdr">
            <span class="dc-dot dot-HEALTHY" />
            <span class="dc-name">出网代理</span>
            <el-tag size="small" effect="plain" type="info">{{ overview?.proxy?.mode || 'ENV' }}</el-tag>
          </div>
          <div class="dc-val">{{ overview?.proxy?.effectiveProxyUrl || 'DIRECT 直连' }}</div>
          <div class="dc-meta mono">连接超时 {{ overview?.proxy?.connectTimeoutSec ?? 8 }}s</div>
        </div>
      </div>

      <p v-if="fullCheckResult" class="check-result" role="status">{{ fullCheckResult }}</p>
      <div v-if="lastFullCheck" class="check-bar mono">
        最近全链路自检 ({{ formatBjt(lastFullCheck.checkedAtUtcMs) }} BJT · 耗时 {{ lastFullCheck.elapsedMs }}ms)：
        K线 {{ lastFullCheck.kline?.healthyCount }}/{{ lastFullCheck.kline?.checkedCount }} ·
        宏观 {{ lastFullCheck.macro?.healthyCount }}/{{ lastFullCheck.macro?.checkedCount }} ·
        日历 {{ lastFullCheck.calendar?.healthyCount }}/{{ lastFullCheck.calendar?.checkedCount }} ·
        代理 {{ lastFullCheck.proxy?.ok ? `正常(${lastFullCheck.proxy.latencyMs}ms)` : `异常(${lastFullCheck.proxy?.message})` }} ·
        AI {{ lastFullCheck.ai?.ok ? '就绪' : '异常' }}
      </div>
    </el-card>

    <!-- UNIFIED TABS (AI MODELS SINGLE SOURCE OF TRUTH LIVES IN /ai-center) -->
    <el-tabs v-model="activeTab" type="border-card" class="hub-tabs">
      <!-- TAB 1: K-LINE DATA SOURCES (DEFAULT) -->
      <el-tab-pane label="K 线数据源" name="kline" lazy>
        <KlineSourcesTab />
      </el-tab-pane>

      <!-- TAB 2: MACRO & ECONOMIC CALENDAR SOURCES -->
      <el-tab-pane label="宏观与日历源" name="macro-cal" lazy>
        <MacroCalendarSourcesTab
          :macro-policy="macroPolicy"
          :calendar-policy="calendarPolicy"
          :macro-sources="macroSources"
          :calendar-sources="calendarSources"
          :saving-macro-policy="savingMacroPolicy"
          :refreshing-macro="refreshingMacro"
          :saving-cal-policy="savingCalPolicy"
          :syncing-cal="syncingCal"
          :probing-key="probingKey"
          @save-macro-policy="saveMacroPolicy"
          @refresh-macro="refreshMacroNow"
          @open-macro-dialog="openMacroDialog"
          @toggle-macro="toggleMacroEnabled"
          @switch-macro="switchMacro"
          @probe-macro="probeMacro"
          @delete-macro="deleteMacro"
          @save-calendar-policy="saveCalendarPolicy"
          @sync-calendar="syncCalendarNow"
          @open-calendar-dialog="openCalDialog"
          @toggle-calendar="toggleCalEnabled"
          @switch-calendar="switchCalendar"
          @probe-calendar="probeCalendar"
          @delete-calendar="deleteCalendar"
        />
      </el-tab-pane>

      <!-- TAB 3: NEWS SOURCES -->
      <el-tab-pane label="新闻资讯源" name="news" lazy>
        <NewsSourcesTab v-if="activeTab === 'news'" />
      </el-tab-pane>

      <!-- TAB 4: MULTI-CHANNEL WEBHOOKS -->
      <el-tab-pane label="Webhook 通道" name="webhooks" lazy>
        <WebhookChannelsTab
          :channels="webhookChannels"
          :notify-on-data-source-failover="Boolean(overview?.webhooks?.notifyOnDataSourceFailover)"
          :notification-persistence="overview?.notificationPersistence"
          :probing-key="probingKey"
          @toggle-failover="toggleFailoverWebhook"
          @open-dialog="openWebhookDialog"
          @toggle-enabled="toggleWebhookEnabled"
          @test-channel="testWebhook"
          @delete-channel="deleteWebhook"
        />
      </el-tab-pane>

      <!-- TAB 5: GLOBAL OUTBOUND PROXY & NETWORK -->
      <el-tab-pane label="出网代理" name="proxy" lazy>
        <ProxyConfigTab
          :proxy-form="proxyForm"
          :proxy-overview="overview?.proxy"
          :saving-proxy="savingProxy"
          :testing-proxy="testingProxy"
          @save="saveProxy"
          @test="runProxyTest"
        />
      </el-tab-pane>
    </el-tabs>

    <!-- UNIFIED CROSS-DOMAIN FAILOVER LOG -->
    <el-card v-if="failoverLog.length > 0" shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">跨域数据源切换与故障转移审计日志（K线 / 宏观 / 日历）</span>
        </div>
      </template>
      <el-table :data="failoverLog" stripe size="small" max-height="220">
        <el-table-column label="时间 (BJT)" width="145">
          <template #default="{ row }"><code class="mono">{{ formatBjt(row.timestampUtcMs) }}</code></template>
        </el-table-column>
        <el-table-column label="域" width="95">
          <template #default="{ row }"><el-tag size="small" effect="dark">{{ row.domain }}</el-tag></template>
        </el-table-column>
        <el-table-column label="切换路径" width="250">
          <template #default="{ row }">
            <code class="mono">{{ row.fromSourceId }}</code> → <code class="mono" style="color: var(--apple-green)">{{ row.toSourceId }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="mode" label="模式" width="150" />
        <el-table-column prop="reason" label="原因" min-width="240" />
      </el-table>
    </el-card>

    <ExternalSourceDialogs
      v-model:macro-dlg-open="macroDlgOpen"
      v-model:cal-dlg-open="calDlgOpen"
      v-model:wh-dlg-open="whDlgOpen"
      :macro-edit-mode="macroEditMode"
      :macro-form="macroForm"
      :cal-edit-mode="calEditMode"
      :cal-form="calForm"
      :wh-edit-mode="whEditMode"
      :wh-form="whForm"
      @save-macro="saveMacroSource"
      @save-calendar="saveCalSource"
      @save-webhook="saveWebhookChannel"
    />
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { apiRequest, formatBjt } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { useUrlTab } from '@/composables/useUrlTab';
import KlineSourcesTab from '@/components/external-sources/KlineSourcesTab.vue';
import NewsSourcesTab from '@/components/external-sources/NewsSourcesTab.vue';
import MacroCalendarSourcesTab from '@/components/external-sources/MacroCalendarSourcesTab.vue';
import WebhookChannelsTab from '@/components/external-sources/WebhookChannelsTab.vue';
import ProxyConfigTab from '@/components/external-sources/ProxyConfigTab.vue';
import ExternalSourceDialogs from '@/components/external-sources/ExternalSourceDialogs.vue';
import {
  getErrorMessage,
  type CalendarFormState,
  type CalendarSourceItem,
  type ExternalSourcesOverview,
  type FailoverLogEntry,
  type FullHealthCheckResult,
  type MacroFormState,
  type MacroSourceItem,
  type ProbeResponse,
  type ProxyFormState,
  type WebhookChannelItem,
  type WebhookFormState
} from '@/components/external-sources/types';
import { healthDotClass as dotClass, healthLabel as healthText } from '@/utils/healthStatus';

const router = useRouter();
const store = useAlpharsixStore();

const { activeTab } = useUrlTab(['kline', 'macro-cal', 'webhooks', 'proxy', 'news'] as const, 'kline');
const overview = ref<ExternalSourcesOverview | null>(null);
const fullChecking = ref(false);
const fullCheckResult = ref('');
const probingKey = ref('');

const savingMacroPolicy = ref(false);
const refreshingMacro = ref(false);
const savingCalPolicy = ref(false);
const syncingCal = ref(false);
const savingProxy = ref(false);
const testingProxy = ref(false);

const macroPolicy = reactive({ autoSwitchEnabled: true, cacheTtlSec: 180 });
const calendarPolicy = reactive({ autoSwitchEnabled: true, fallbackToSeedOnFailure: true });
const proxyForm = reactive<ProxyFormState>({
  mode: 'ENV',
  proxyUrl: '',
  proxyPoolText: '',
  autoFailoverProxy: true,
  fallbackDirectOnProxyFailure: false,
  noProxyText: 'localhost, 127.0.0.1, ::1',
  connectTimeoutSec: 8,
  testUrl: ''
});

// Dialogs
const macroDlgOpen = ref(false);
const macroEditMode = ref(false);
const macroForm = reactive<MacroFormState>({
  id: '',
  name: '',
  type: 'EASTMONEY',
  enabled: true,
  priority: 10,
  baseUrl: '',
  apiKey: '',
  timeoutSec: 8,
  proxyPolicy: 'DIRECT',
  description: '',
  overridesText: ''
});

const calDlgOpen = ref(false);
const calEditMode = ref(false);
const calForm = reactive<CalendarFormState>({
  id: '',
  name: '',
  type: 'FOREX_FACTORY_JSON',
  enabled: true,
  priority: 10,
  urlsText: '',
  apiKey: '',
  timeoutSec: 10,
  proxyPolicy: 'AUTO',
  description: ''
});

const whDlgOpen = ref(false);
const whEditMode = ref(false);
const whForm = reactive<WebhookFormState>({
  id: '',
  name: '',
  provider: 'GENERIC',
  enabled: true,
  url: '',
  urlEnv: '',
  secret: '',
  notifyAlerts: true,
  notifyBriefings: true,
  notifyFailover: true,
  description: ''
});

const macroSources = computed<MacroSourceItem[]>(() => overview.value?.macro?.sources || []);
const activeMacroSource = computed(() => macroSources.value.find((s) => s.active) || macroSources.value[0]);
const calendarSources = computed<CalendarSourceItem[]>(() => overview.value?.calendar?.sources || []);
const activeCalendarSource = computed(() => calendarSources.value.find((s) => s.active) || calendarSources.value[0]);
const aiModels = computed<unknown[]>(() => overview.value?.ai?.models || []);
const webhookChannels = computed<WebhookChannelItem[]>(() => overview.value?.webhooks?.channels || []);
const enabledWebhookCount = computed(() => webhookChannels.value.filter((c) => c.enabled).length);
const failoverLog = computed<FailoverLogEntry[]>(() => overview.value?.failoverLog || []);
const lastFullCheck = computed<FullHealthCheckResult | null>(() => overview.value?.lastFullCheck || null);

function applyOverview(data: ExternalSourcesOverview | null | undefined) {
  overview.value = data ?? null;
  if (data?.kline) store.dataSourcesState = data.kline;
  if (data?.macro) {
    macroPolicy.autoSwitchEnabled = Boolean(data.macro.autoSwitchEnabled);
    macroPolicy.cacheTtlSec = Number(data.macro.cacheTtlSec || 180);
  }
  if (data?.calendar) {
    calendarPolicy.autoSwitchEnabled = Boolean(data.calendar.autoSwitchEnabled);
    calendarPolicy.fallbackToSeedOnFailure = Boolean(data.calendar.fallbackToSeedOnFailure);
  }
  if (data?.proxy) {
    proxyForm.mode = data.proxy.mode || 'ENV';
    proxyForm.proxyUrl = data.proxy.proxyUrl || '';
    proxyForm.proxyPoolText = (data.proxy.proxyPool || []).join('\n');
    proxyForm.autoFailoverProxy = data.proxy.autoFailoverProxy !== undefined ? Boolean(data.proxy.autoFailoverProxy) : true;
    proxyForm.fallbackDirectOnProxyFailure = Boolean(data.proxy.fallbackDirectOnProxyFailure);
    proxyForm.noProxyText = (data.proxy.noProxyHosts || []).join(', ');
    proxyForm.connectTimeoutSec = Number(data.proxy.connectTimeoutSec || 8);
    proxyForm.testUrl = data.proxy.testUrl || '';
  }
}

async function loadOverview() {
  try {
    const res = await apiRequest<ExternalSourcesOverview>('/external-sources/overview');
    applyOverview(res);
  } catch (e: unknown) {
    ElMessage.error(`加载外部接口中心失败: ${getErrorMessage(e)}`);
  }
}

async function runFullCheck(allowAutoSwitch: boolean) {
  if (fullChecking.value) return;
  fullChecking.value = true;
  try {
    if (allowAutoSwitch) {
      try {
        await ElMessageBox.confirm(
          '本次检查将按已保存的策略允许 K 线、宏观和财经日历切换数据源。K 线也可能在高优先级源恢复时切回。是否继续？',
          '确认检查并允许切源',
          { type: 'warning', confirmButtonText: '允许切源并检查', cancelButtonText: '取消' }
        );
      } catch {
        return;
      }
    }
    fullCheckResult.value = '';
    const res = await apiRequest<FullHealthCheckResult>('/external-sources/health-check', 'POST', { allowAutoSwitch });
    if (res?.overview) applyOverview(res.overview);
    const domains = [['kline', 'K 线'], ['macro', '宏观'], ['calendar', '财经日历']] as const;
    const switched = domains.flatMap(([key, label]) => {
      const result = res?.[key];
      const destination = result?.switchOutcome?.activeSourceName || result?.activeSourceId;
      return result?.autoSwitched === true ? [destination ? `${label} → ${destination}` : label] : [];
    });
    const reported = domains.every(([key]) => typeof res?.[key]?.autoSwitched === 'boolean');
    fullCheckResult.value = switched.length
      ? `检查完成，已切源：${switched.join('、')}`
      : !allowAutoSwitch ? '检查完成。本次未授权自动切源。'
      : reported ? '检查完成，未触发切源。' : '检查完成，服务端未返回完整切源结果。';
    try {
      await store.refreshSystemStatus();
    } catch {
      ElMessage.warning('检查已完成，系统状态未刷新。');
    }
  } catch (e: unknown) {
    fullCheckResult.value = allowAutoSwitch
      ? '未能确认检查结果，请先刷新全量状态核对当前数据源。'
      : '未能读取检查结果，本次未授权自动切源。';
    ElMessage.error(`全链路自检未确认: ${getErrorMessage(e)}`);
  } finally {
    fullChecking.value = false;
  }
}

// --- Macro actions ---
async function saveMacroPolicy() {
  savingMacroPolicy.value = true;
  try {
    await apiRequest('/external-sources/macro/settings', 'PUT', { ...macroPolicy });
    await loadOverview();
    ElMessage.success('宏观数据源策略已保存');
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { savingMacroPolicy.value = false; }
}
async function refreshMacroNow() {
  refreshingMacro.value = true;
  try {
    const res = await apiRequest<ProbeResponse>('/macro/refresh', 'POST');
    await loadOverview();
    ElMessage.success(`宏观因子已刷新 (${res.sourceName || res.sourceId || '活跃源'})`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { refreshingMacro.value = false; }
}
async function switchMacro(id: string) {
  try {
    await apiRequest('/external-sources/macro/switch', 'POST', { sourceId: id, triggerRefresh: true });
    await loadOverview();
    ElMessage.success(`已实时切换宏观风向源至 ${id}`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
async function probeMacro(id: string) {
  probingKey.value = `macro:${id}`;
  try {
    const res = await apiRequest<ProbeResponse>(`/external-sources/macro/sources/${encodeURIComponent(id)}/test`, 'POST');
    await loadOverview();
    res.ok ? ElMessage.success(`[${res.name}] ${res.message} (${res.latencyMs}ms)`) : ElMessage.warning(`[${res.name}] ${res.message}`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { probingKey.value = ''; }
}
async function toggleMacroEnabled(row: MacroSourceItem, enabled: boolean) {
  try {
    await apiRequest(`/external-sources/macro/sources/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled, apiKey: '' });
    await loadOverview();
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
function openMacroDialog(row: MacroSourceItem | null) {
  macroEditMode.value = Boolean(row);
  macroForm.id = row?.id || '';
  macroForm.name = row?.name || '';
  macroForm.type = row?.type || 'YAHOO_FINANCE';
  macroForm.enabled = row ? Boolean(row.enabled) : true;
  macroForm.priority = row?.priority ?? 10;
  macroForm.baseUrl = row?.baseUrl || 'https://query2.finance.yahoo.com';
  macroForm.apiKey = '';
  macroForm.timeoutSec = row?.timeoutSec ?? 8;
  macroForm.proxyPolicy = row?.proxyPolicy || 'DIRECT';
  macroForm.description = row?.description || '';
  macroForm.overridesText = Object.entries(row?.factorSymbolOverrides || {}).map(([k, v]) => `${k}=${v}`).join('\n');
  macroDlgOpen.value = true;
}
async function saveMacroSource() {
  const ov: Record<string, string> = {};
  for (const line of macroForm.overridesText.split(/\r?\n/)) {
    const eq = line.indexOf('=');
    if (eq > 0) ov[line.slice(0, eq).trim().toUpperCase()] = line.slice(eq + 1).trim();
  }
  const payload = { ...macroForm, factorSymbolOverrides: ov };
  try {
    if (macroEditMode.value) {
      await apiRequest(`/external-sources/macro/sources/${encodeURIComponent(macroForm.id)}`, 'PUT', payload);
    } else {
      await apiRequest('/external-sources/macro/sources', 'POST', payload);
    }
    macroDlgOpen.value = false;
    await loadOverview();
    ElMessage.success('宏观数据源已保存');
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
async function deleteMacro(row: MacroSourceItem) {
  try {
    await ElMessageBox.confirm(`确认删除宏观数据源「${row.name}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/external-sources/macro/sources/${encodeURIComponent(row.id)}`, 'DELETE');
    await loadOverview();
    ElMessage.success('已删除');
  } catch (e: unknown) { if (e !== 'cancel') ElMessage.error(getErrorMessage(e)); }
}

// --- Calendar actions ---
async function saveCalendarPolicy() {
  savingCalPolicy.value = true;
  try {
    await apiRequest('/external-sources/calendar/settings', 'PUT', { ...calendarPolicy });
    await loadOverview();
    ElMessage.success('财经日历策略已保存');
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { savingCalPolicy.value = false; }
}
async function syncCalendarNow() {
  syncingCal.value = true;
  try {
    const res = await apiRequest<ProbeResponse>('/calendar/sync', 'POST', {});
    await loadOverview();
    await store.refreshCalendarEvents();
    ElMessage.success(res.synced ? `日历同步成功 (${res.provider}, 获取 ${res.fetchedCount} 条)` : `远程未获取到事件，已处理兜底`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { syncingCal.value = false; }
}
async function switchCalendar(id: string) {
  try {
    await apiRequest('/external-sources/calendar/switch', 'POST', { sourceId: id });
    await loadOverview();
    ElMessage.success(`已实时切换财经日历源至 ${id}`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
async function probeCalendar(id: string) {
  probingKey.value = `cal:${id}`;
  try {
    const res = await apiRequest<ProbeResponse>(`/external-sources/calendar/sources/${encodeURIComponent(id)}/test`, 'POST');
    await loadOverview();
    res.ok ? ElMessage.success(`[${res.name}] ${res.message} (${res.latencyMs}ms)`) : ElMessage.warning(`[${res.name}] ${res.message}`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { probingKey.value = ''; }
}
async function toggleCalEnabled(row: CalendarSourceItem, enabled: boolean) {
  try {
    await apiRequest(`/external-sources/calendar/sources/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled, apiKey: '' });
    await loadOverview();
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
function openCalDialog(row: CalendarSourceItem | null) {
  calEditMode.value = Boolean(row);
  calForm.id = row?.id || '';
  calForm.name = row?.name || '';
  calForm.type = row?.type || 'FOREX_FACTORY_JSON';
  calForm.enabled = row ? Boolean(row.enabled) : true;
  calForm.priority = row?.priority ?? 10;
  calForm.urlsText = (row?.urls || []).join('\n');
  calForm.apiKey = '';
  calForm.timeoutSec = row?.timeoutSec ?? 10;
  calForm.proxyPolicy = row?.proxyPolicy || 'AUTO';
  calForm.description = row?.description || '';
  calDlgOpen.value = true;
}
async function saveCalSource() {
  const urls = calForm.urlsText.split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
  const payload = { ...calForm, urls };
  try {
    if (calEditMode.value) {
      await apiRequest(`/external-sources/calendar/sources/${encodeURIComponent(calForm.id)}`, 'PUT', payload);
    } else {
      await apiRequest('/external-sources/calendar/sources', 'POST', payload);
    }
    calDlgOpen.value = false;
    await loadOverview();
    ElMessage.success('财经日历源已保存');
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
async function deleteCalendar(row: CalendarSourceItem) {
  try {
    await ElMessageBox.confirm(`确认删除财经日历源「${row.name}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/external-sources/calendar/sources/${encodeURIComponent(row.id)}`, 'DELETE');
    await loadOverview();
    ElMessage.success('已删除');
  } catch (e: unknown) { if (e !== 'cancel') ElMessage.error(getErrorMessage(e)); }
}

// --- Webhook actions ---
async function toggleFailoverWebhook(enabled: boolean) {
  try {
    await apiRequest('/external-sources/webhooks/settings', 'PUT', { notifyOnDataSourceFailover: enabled });
    await loadOverview();
    ElMessage.success(enabled ? '已开启数据源故障切换 Webhook 告警' : '已关闭数据源故障切换 Webhook 告警');
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
async function toggleWebhookEnabled(row: WebhookChannelItem, enabled: boolean) {
  try {
    await apiRequest(`/external-sources/webhooks/channels/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled, secret: '' });
    await loadOverview();
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
async function testWebhook(id: string) {
  probingKey.value = `wh:${id}`;
  try {
    const res = await apiRequest<ProbeResponse>(`/external-sources/webhooks/channels/${encodeURIComponent(id)}/test`, 'POST');
    await loadOverview();
    res.ok ? ElMessage.success(`[${res.name}] ${res.message} (${res.latencyMs}ms)`) : ElMessage.warning(`[${res.name}] ${res.message}`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { probingKey.value = ''; }
}
function openWebhookDialog(row: WebhookChannelItem | null) {
  whEditMode.value = Boolean(row);
  whForm.id = row?.id || '';
  whForm.name = row?.name || '';
  whForm.provider = row?.provider || 'GENERIC';
  whForm.enabled = row ? Boolean(row.enabled) : true;
  whForm.url = row?.url || '';
  whForm.urlEnv = row?.urlEnv || '';
  whForm.secret = '';
  whForm.notifyAlerts = row ? Boolean(row.notifyAlerts) : true;
  whForm.notifyBriefings = row ? Boolean(row.notifyBriefings) : true;
  whForm.notifyFailover = row ? Boolean(row.notifyFailover) : true;
  whForm.description = row?.description || '';
  whDlgOpen.value = true;
}
async function saveWebhookChannel() {
  try {
    if (whEditMode.value) {
      await apiRequest(`/external-sources/webhooks/channels/${encodeURIComponent(whForm.id)}`, 'PUT', { ...whForm });
    } else {
      await apiRequest('/external-sources/webhooks/channels', 'POST', { ...whForm });
    }
    whDlgOpen.value = false;
    await loadOverview();
    ElMessage.success('Webhook 通道已保存');
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); }
}
async function deleteWebhook(row: WebhookChannelItem) {
  try {
    await ElMessageBox.confirm(`确认删除 Webhook 通道「${row.name}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/external-sources/webhooks/channels/${encodeURIComponent(row.id)}`, 'DELETE');
    await loadOverview();
    ElMessage.success('已删除');
  } catch (e: unknown) { if (e !== 'cancel') ElMessage.error(getErrorMessage(e)); }
}

// --- Proxy actions ---
async function saveProxy() {
  savingProxy.value = true;
  try {
    const noProxyHosts = proxyForm.noProxyText.split(/[,\n]/).map((s) => s.trim()).filter(Boolean);
    const proxyPool = proxyForm.proxyPoolText.split(/[,\n]/).map((s) => s.trim()).filter(Boolean);
    await apiRequest('/external-sources/proxy', 'PUT', {
      mode: proxyForm.mode,
      proxyUrl: proxyForm.proxyUrl.trim(),
      proxyPool,
      autoFailoverProxy: proxyForm.autoFailoverProxy,
      fallbackDirectOnProxyFailure: proxyForm.fallbackDirectOnProxyFailure,
      noProxyHosts,
      connectTimeoutSec: proxyForm.connectTimeoutSec,
      testUrl: proxyForm.testUrl.trim()
    });
    await loadOverview();
    ElMessage.success('全局出网代理与节点池策略已保存并热生效');
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { savingProxy.value = false; }
}
async function runProxyTest() {
  testingProxy.value = true;
  try {
    const res = await apiRequest<ProbeResponse>('/external-sources/proxy/test', 'POST', { testUrl: proxyForm.testUrl.trim() });
    await loadOverview();
    res.ok
      ? ElMessage.success(`网络连通正常 · ${res.latencyMs}ms (${res.effectiveProxy})`)
      : ElMessage.warning(`网络探测异常: ${res.message}`);
  } catch (e: unknown) { ElMessage.error(getErrorMessage(e)); } finally { testingProxy.value = false; }
}

onMounted(loadOverview);
</script>

<style scoped>
.hub-banner-top {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 14px;
  flex-wrap: wrap;
}
.check-result { margin: 12px 0 0; font-size: 12px; color: var(--text-secondary); overflow-wrap: anywhere; }
.hub-title { font-size: 16px; font-weight: 600; letter-spacing: -0.015em; color: var(--text-primary); }
.hub-sub { font-size: 12px; color: var(--text-secondary); margin-top: 3px; }
.domain-cards {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 10px;
}
.domain-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 11px 13px;
  cursor: pointer;
  transition: border-color 0.15s ease, background-color 0.15s ease, box-shadow 0.15s ease;
}
.domain-card:hover { border-color: var(--border-strong); background: var(--bg-hover); }
.domain-card.active {
  border-color: var(--apple-blue);
  box-shadow: 0 0 0 1px var(--tint-blue-border);
  background: var(--tint-blue);
}
.dc-hdr { display: flex; align-items: center; gap: 6px; margin-bottom: 6px; }
.dc-name { font-size: 12px; color: var(--text-secondary); font-weight: 600; flex: 1; }
.dc-val { font-size: 13.5px; font-weight: 600; color: var(--text-primary); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dc-meta { font-size: 11px; color: var(--text-tertiary); margin-top: 3px; }
.dc-dot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; background: var(--text-tertiary); }
.dot-HEALTHY { background: var(--apple-green); box-shadow: 0 0 6px var(--tint-green-border); }
.dot-DEGRADED { background: var(--apple-orange); }
.dot-UNHEALTHY { background: var(--apple-red); box-shadow: 0 0 6px var(--tint-red-border); }
.dot-DISABLED { background: var(--text-tertiary); }
.dot-UNKNOWN { background: var(--text-tertiary); }
.check-bar {
  margin-top: 10px;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--tint-blue);
  border: 1px solid var(--tint-blue-border);
  font-size: 11.5px;
  color: var(--apple-blue);
}
.hub-tabs {
  border: 1px solid var(--border-hairline) !important;
  background: var(--bg-card) !important;
  border-radius: 14px !important;
  overflow: hidden;
  box-shadow: var(--shadow-card);
}
.hub-tabs :deep(.el-tabs__header) {
  background: var(--bg-subtle) !important;
  border-bottom: 1px solid var(--border-hairline) !important;
}
.hub-tabs :deep(.el-tabs__item.is-active) {
  background: var(--bg-card) !important;
  border-color: var(--border-hairline) !important;
}
.tab-body { display: flex; flex-direction: column; gap: 12px; }
.toolbar-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 9px 12px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
}
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.sub-mono { font-size: 11px; color: var(--text-tertiary); }
.sub-desc { font-size: 11px; color: var(--text-secondary); margin-top: 2px; }
.ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 170px; }
.form-row-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.proxy-grid { display: grid; grid-template-columns: 1.3fr 1fr; gap: 16px; align-items: start; }
.proxy-info-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 15px;
}
.proxy-info-title { font-size: 13px; font-weight: 600; color: var(--text-primary); margin-bottom: 10px; }
.section-sub-hdr { font-size: 13px; font-weight: 600; color: var(--text-primary); }
@media (max-width: 700px) {
  .news-config-view .hub-banner { display: none; }
}
@media (max-width: 960px) {
  .proxy-grid { grid-template-columns: 1fr; }
}
</style>
