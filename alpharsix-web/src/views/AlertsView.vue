<template>
  <div class="page-section">
    <AdminPageHeader
      title="预警中心"
      subtitle="实时技术指标提醒流、自定义价位条件预警、规则胜率与监控配置"
      icon="Bell"
    />

    <!-- TOP KPI SUMMARY -->
    <div class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">消息提醒引擎状态</div>
        <div class="kpi-val" :style="{ color: form.enabled ? 'var(--apple-green)' : 'var(--apple-red)' }">
          {{ form.enabled ? '已启用' : '已暂停' }}
        </div>
        <div class="kpi-sub">
          最低级别 {{ severityLabel(form.minSeverity) }} · 冷却 {{ form.cooldownSec }}s
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">已开启提醒品种</div>
        <div class="kpi-val" style="color: var(--apple-blue)">
          {{ enabledSymbolCount }} / {{ allInstrumentRows.length }}
        </div>
        <div class="kpi-sub">
          {{ scopeMode === 'all' ? '全部品种模式（自动覆盖全量品种）' : '指定品种模式（仅对已勾选品种提醒）' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">生效提醒消息数</div>
        <div class="kpi-val" style="color: var(--apple-orange)">
          {{ store.activeLiveAlerts.length }}
        </div>
        <div class="kpi-sub">
          高优先级 {{ activeHighCount }} 条 · 未读 {{ store.unreadAlertCount }} 条
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">推送渠道状态</div>
        <div class="kpi-val" style="font-size: 16px; margin-top: 9px">
          <el-tag size="small" :type="store.alertPopupEnabled ? 'success' : 'info'" effect="dark" style="margin-right: 5px">站内弹窗</el-tag>
          <el-tag size="small" :type="store.alertSoundEnabled ? 'success' : 'info'" effect="dark" style="margin-right: 5px">提示音</el-tag>
          <el-tag size="small" :type="form.webhookEnabled ? 'warning' : 'info'" effect="dark">Webhook</el-tag>
        </div>
        <div class="kpi-sub">
          {{ form.webhookEnabled ? 'Webhook 外部推送已开启' : 'Webhook 未启用 · 浏览器端实时提醒' }}
        </div>
      </div>
    </div>

    <el-alert
      v-if="!store.indicatorEngineEnabled"
      type="warning"
      show-icon
      :closable="false"
      title="技术指标计算总开关当前处于关闭状态，请在「技术指标雷达 → 指标参数配置」中开启后方可生成新提醒。"
    />

    <el-alert
      v-if="store.alertPersistence?.healthStatus === 'DEGRADED' && store.alertPersistence?.warnings?.length"
      type="error"
      show-icon
      :closable="false"
      :title="`通知配置持久化降级警告：${store.alertPersistence.warnings.join('；')}`"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
            <span class="card-hdr-title">消息提醒管理中心</span>
            <el-tag v-if="isDirty" type="warning" size="small" effect="dark">有未保存更改</el-tag>
            <el-tag v-else type="success" size="small" effect="plain">配置已同步</el-tag>
            <el-tag
              v-if="store.alertPersistence"
              size="small"
              :type="store.alertPersistence.durableDatabase ? 'success' : 'info'"
              effect="plain"
            >
              {{ store.alertPersistence.durableDatabase ? 'PostgreSQL 持久化' : '本地 YAML 持久化' }}
              <template v-if="(store.alertPersistence.lastSavedUtcMs ?? 0) > 0">
                · {{ formatBjt(store.alertPersistence.lastSavedUtcMs) }}
              </template>
            </el-tag>
          </div>
          <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
            <template v-if="activeTab === 'rules'">
              <el-switch
                v-model="form.enabled"
                active-text="启用消息提醒"
                inactive-text="暂停全部提醒"
              />
              <el-button size="small" :loading="saving" type="primary" @click="saveConfig(false)">
                保存提醒配置
              </el-button>
              <el-button
                size="small"
                type="success"
                plain
                :loading="savingAndSyncing"
                @click="saveConfig(true)"
              >
                保存并立即刷新行情
              </el-button>
            </template>
            <template v-else-if="activeTab === 'custom'">
              <el-button size="small" @click="store.refreshCustomAlerts()">刷新规则</el-button>
              <el-button size="small" type="primary" @click="openCreateCustomRule">+ 新建自定义预警</el-button>
            </template>
          </div>
        </div>
      </template>

      <el-tabs v-model="activeTab">
        <!-- TAB 1: ALERT MESSAGE LOG (DEFAULT) -->
        <el-tab-pane :label="`实时消息流 (${filteredAlertLog.length})`" name="history" lazy>
          <AlertHistoryLogTab
            v-model:log-sym="logSym"
            v-model:log-tf="logTf"
            v-model:log-sev="logSev"
            v-model:log-cat="logCat"
            v-model:log-keyword="logKeyword"
            v-model:log-only-monitored="logOnlyMonitored"
            :alerts="filteredAlertLog"
            :alert-states="store.alertStates"
            :log-symbol-options="logSymbolOptions"
            :unread-alert-count="store.unreadAlertCount"
            @mark-all-read="store.markAlertsRead()"
            @open-chart="openChart"
            @set-lifecycle="setAlertLifecycle"
          />
        </el-tab-pane>

        <!-- TAB 2: CUSTOM USER PRICE / CONDITION ALERTS -->
        <el-tab-pane :label="`条件预警 (${store.customAlertRules.length})`" name="custom" lazy>
          <AlertCustomRulesTab
            :rules="customAlertRulesList"
            @refresh="store.refreshCustomAlerts()"
            @create="openCreateCustomRule"
            @toggle="toggleCustomRule"
            @edit="openEditCustomRule"
            @remove="removeCustomRule"
          />
        </el-tab-pane>

        <!-- TAB 3: ALERT RULE HISTORICAL QUALITY LEADERBOARD -->
        <el-tab-pane label="规则胜率榜" name="quality" lazy>
          <AlertQualityTab :quality-report="qualityReport" />
        </el-tab-pane>

        <!-- TAB 4: MERGED MONITORED SYMBOLS + RULES & QUIET HOURS -->
        <el-tab-pane :label="`提醒配置 (${enabledSymbolCount}/${allInstrumentRows.length})`" name="rules" lazy>
          <div class="cfg-section-hdr">1. 监控品种范围</div>
          <div class="scope-bar">
            <div class="scope-left">
              <span class="scope-lbl">提醒范围模式：</span>
              <el-radio-group v-model="scopeMode" size="small" @change="onScopeModeChange">
                <el-radio-button value="all">监控全部品种</el-radio-button>
                <el-radio-button value="custom">仅监控指定品种</el-radio-button>
              </el-radio-group>
            </div>

            <div class="scope-actions">
              <el-button size="small" @click="selectAllSymbols">全选</el-button>
              <el-button size="small" @click="selectActiveDataSymbols">仅选当前活跃品种</el-button>
              <el-button size="small" @click="selectByAssetClass('METAL')">仅选贵金属</el-button>
              <el-button size="small" @click="selectByAssetClass('FX_MAJOR')">仅选主流直盘</el-button>
              <el-button size="small" @click="selectByAssetClass('FX_CROSS')">仅选交叉盘</el-button>
              <el-button size="small" type="danger" plain @click="clearSelectedSymbols">清空</el-button>
            </div>
          </div>

          <div class="filter-bar">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <el-input
                v-model="symSearch"
                size="small"
                placeholder="搜索品种代码 (如 XAUUSD)"
                clearable
                style="width: 210px"
              />
              <el-select v-model="assetFilter" size="small" style="width: 140px">
                <el-option label="全部资产类别" value="ALL" />
                <el-option label="贵金属 (METAL)" value="METAL" />
                <el-option label="主流直盘 (FX_MAJOR)" value="FX_MAJOR" />
                <el-option label="交叉盘 (FX_CROSS)" value="FX_CROSS" />
              </el-select>
              <el-checkbox v-model="onlyEnabledRows">仅看已开启提醒品种</el-checkbox>
            </div>
            <span class="hint-text">
              关闭某品种提醒后，将不再触发站内弹窗、声音提示、桌面通知与 Webhook 推送（K 线图技术指标仍正常计算）
            </span>
          </div>

          <div v-if="scopeMode === 'custom'" class="selected-tags-strip">
            <span class="scope-lbl">当前已选提醒品种：</span>
            <template v-if="form.monitoredSymbols.length > 0">
              <el-tag
                v-for="sym in form.monitoredSymbols"
                :key="sym"
                size="small"
                effect="dark"
                closable
                @close="toggleSymbol(sym, false)"
              >
                {{ sym }}
              </el-tag>
            </template>
            <el-tag v-else size="small" type="danger" effect="plain">
              未选择任何品种（保存前请至少勾选 1 个品种，或关闭右上角总开关）
            </el-tag>
          </div>

          <el-table :data="filteredInstrumentRows" stripe size="small" max-height="490">
            <el-table-column label="开启提醒" width="105" align="center">
              <template #default="{ row }">
                <el-switch
                  :model-value="isRowEnabled(row.symbol)"
                  :disabled="!form.enabled"
                  @change="(val: string | number | boolean) => toggleSymbol(row.symbol, Boolean(val))"
                />
              </template>
            </el-table-column>

            <el-table-column label="品种代码" width="115">
              <template #default="{ row }">
                <b class="mono">{{ row.symbol }}</b>
              </template>
            </el-table-column>

            <el-table-column label="资产类别" width="120">
              <template #default="{ row }">
                <el-tag
                  size="small"
                  effect="plain"
                  :type="row.assetClass === 'METAL' ? 'warning' : (row.assetClass === 'FX_MAJOR' ? 'primary' : 'success')"
                >
                  {{ assetClassLabel(row.assetClass) }}
                </el-tag>
              </template>
            </el-table-column>

            <el-table-column prop="profile" label="品种画像" width="165">
              <template #default="{ row }">
                <span class="mono" style="font-size: 11.5px; color: var(--text-secondary)">{{ row.profile || '—' }}</span>
              </template>
            </el-table-column>

            <el-table-column label="行情数据状态" width="120">
              <template #default="{ row }">
                <el-tag v-if="row.hasLiveData" size="small" type="success" effect="dark">实时监控中</el-tag>
                <el-tag v-else size="small" type="info" effect="plain">未加载数据</el-tag>
              </template>
            </el-table-column>

            <el-table-column label="最近提醒数" width="110" align="center">
              <template #default="{ row }">
                <el-button
                  v-if="row.alertCount > 0"
                  link
                  type="primary"
                  size="small"
                  @click="inspectSymbolAlerts(row.symbol)"
                >
                  {{ row.alertCount }} 条
                  <span v-if="row.highCount > 0" style="color: var(--apple-red); margin-left: 3px">({{ row.highCount }} 高)</span>
                </el-button>
                <span v-else class="hint-text">0</span>
              </template>
            </el-table-column>

            <el-table-column label="最新提醒摘要" min-width="260">
              <template #default="{ row }">
                <div v-if="row.latestAlert" class="latest-brief">
                  <el-tag
                    size="small"
                    effect="dark"
                    :type="row.latestAlert.severity === 'HIGH' ? 'danger' : (row.latestAlert.severity === 'MEDIUM' ? 'warning' : 'info')"
                    style="margin-right: 6px"
                  >
                    {{ row.latestAlert.severity }}
                  </el-tag>
                  <span>{{ row.latestAlert.title }}</span>
                  <span class="mono hint-text" style="margin-left: 8px">
                    {{ formatBjt(row.latestAlert.utcTimestampMs) }} BJT
                  </span>
                </div>
                <span v-else class="hint-text">当前批次暂无触发记录</span>
              </template>
            </el-table-column>

            <el-table-column label="操作" width="145" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click="inspectSymbolAlerts(row.symbol)">消息</el-button>
                <el-button link type="success" size="small" @click="openChart(row.symbol, 'M15')">看K线</el-button>
              </template>
            </el-table-column>
          </el-table>
          <div class="cfg-section-hdr" style="margin-top: 18px">2. 触发规则、免打扰与通知渠道</div>
          <AlertRulesConfigTab
            v-model:alert-popup-enabled="store.alertPopupEnabled"
            v-model:alert-sound-enabled="store.alertSoundEnabled"
            :form="form"
            :webhook-channels="webhookChannels"
            :desktop-notify-enabled="store.desktopNotifyEnabled"
            @toggle-desktop-notify="(v) => store.toggleDesktopNotify(v)"
            @test-chime="store.playAlertChime(true)"
            @manage-webhooks="router.push({ path: '/external-sources', query: { tab: 'webhooks' } })"
          />
        </el-tab-pane>
      </el-tabs>
    </el-card>
    <CustomAlertDialog ref="customAlertDialogRef" @saved="store.refreshCustomAlerts()" />
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, formatBjt } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import type { AlertConfig, LiveAlert } from '@/types/alpharsix';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import CustomAlertDialog from '@/components/CustomAlertDialog.vue';
import AlertRulesConfigTab from '@/components/alerts/AlertRulesConfigTab.vue';
import AlertHistoryLogTab from '@/components/alerts/AlertHistoryLogTab.vue';
import AlertCustomRulesTab from '@/components/alerts/AlertCustomRulesTab.vue';
import AlertQualityTab from '@/components/alerts/AlertQualityTab.vue';
import {
  assetClassLabel,
  getAlertErrorMessage,
  severityLabel,
  type AlertFormState,
  type AlertInstrumentRow,
  type AlertQualityReport,
  type CustomAlertRuleItem,
  type WebhookChannelSummary
} from '@/components/alerts/types';

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();

const { activeTab } = useUrlTab(['history', 'custom', 'quality', 'rules'] as const, 'history');
watch(
  () => route.query.tab,
  (raw) => {
    const val = Array.isArray(raw) ? raw[0] : raw;
    if (val === 'symbols') {
      activeTab.value = 'rules';
    }
  },
  { immediate: true }
);
const webhookChannels = ref<WebhookChannelSummary[]>([]);
const customAlertDialogRef = ref<InstanceType<typeof CustomAlertDialog> | null>(null);
const qualityReport = computed<AlertQualityReport | null>(() => (store.alertQuality as AlertQualityReport | null) ?? null);
const customAlertRulesList = computed<CustomAlertRuleItem[]>(() => store.customAlertRules as CustomAlertRuleItem[]);
const scopeMode = ref<'all' | 'custom'>('all');
const symSearch = ref('');
const assetFilter = ref('ALL');
const onlyEnabledRows = ref(false);

const logSym = ref('ALL');
const logTf = ref('ALL');
const logSev = ref('ALL');
const logCat = ref('ALL');
const logKeyword = ref('');
const logOnlyMonitored = ref(true);

const saving = ref(false);
const savingAndSyncing = ref(false);
const savedSnapshot = ref('');

const form = reactive<AlertFormState>({
  enabled: true,
  cooldownSec: 300,
  minSeverity: 'INFO',
  monitoredSymbols: [],
  monitoredTimeframes: ['MICRO', 'M5', 'M15', 'M30', 'H1', 'H4'],
  enableEmaCross: true,
  enableMacdCross: true,
  enableRsiExtreme: true,
  enableKdjCross: true,
  enableBollBreakout: true,
  enableBollSqueeze: true,
  enablePocBreakout: true,
  enableVolumeSpike: true,
  enableAlpharsixResonance: true,
  enableCapitalBomb: true,
  enableKeyLevelBreakout: true,
  enableLiquiditySweep: true,
  keyLevelMinStrength: 45,
  quietHoursEnabled: false,
  quietHoursStartBjt: 1,
  quietHoursEndBjt: 7,
  quietHoursAllowHigh: true,
  webhookEnabled: false,
  webhookUrl: ''
});

function buildNormalizedPayload(): AlertFormState {
  return {
    enabled: form.enabled,
    cooldownSec: Number(form.cooldownSec) || 0,
    minSeverity: form.minSeverity || 'INFO',
    monitoredSymbols: scopeMode.value === 'all' ? [] : [...form.monitoredSymbols],
    monitoredTimeframes: [...form.monitoredTimeframes],
    enableEmaCross: form.enableEmaCross,
    enableMacdCross: form.enableMacdCross,
    enableRsiExtreme: form.enableRsiExtreme,
    enableKdjCross: form.enableKdjCross,
    enableBollBreakout: form.enableBollBreakout,
    enableBollSqueeze: form.enableBollSqueeze,
    enablePocBreakout: form.enablePocBreakout,
    enableVolumeSpike: form.enableVolumeSpike,
    enableAlpharsixResonance: form.enableAlpharsixResonance,
    enableCapitalBomb: form.enableCapitalBomb,
    enableKeyLevelBreakout: form.enableKeyLevelBreakout,
    enableLiquiditySweep: form.enableLiquiditySweep,
    keyLevelMinStrength: Number(form.keyLevelMinStrength ?? 45),
    quietHoursEnabled: form.quietHoursEnabled,
    quietHoursStartBjt: Number(form.quietHoursStartBjt) || 0,
    quietHoursEndBjt: Number(form.quietHoursEndBjt) || 0,
    quietHoursAllowHigh: form.quietHoursAllowHigh,
    webhookEnabled: form.webhookEnabled,
    webhookUrl: (form.webhookUrl || '').trim()
  };
}

const isDirty = computed(() => {
  if (!savedSnapshot.value) return false;
  return JSON.stringify(buildNormalizedPayload()) !== savedSnapshot.value;
});

const allInstrumentRows = computed<AlertInstrumentRow[]>(() => {
  const bySym = new Map<string, { symbol: string; assetClass: string; profile: string }>();
  for (const inst of store.instruments) {
    if (!inst?.symbol) continue;
    const sym = String(inst.symbol).toUpperCase();
    bySym.set(sym, {
      symbol: sym,
      assetClass: inst.assetClass || 'FX_MAJOR',
      profile: inst.profile || ''
    });
  }
  const extraSyms = [...store.activeSymbols, ...form.monitoredSymbols];
  for (const raw of extraSyms) {
    const sym = String(raw || '').toUpperCase();
    if (sym && !bySym.has(sym)) {
      bySym.set(sym, { symbol: sym, assetClass: 'FX_MAJOR', profile: '' });
    }
  }

  const activeSet = new Set(store.activeSymbols.map((s) => s.toUpperCase()));
  const alertsBySym = new Map<string, LiveAlert[]>();
  for (const a of store.liveAlerts) {
    const sym = String(a?.symbol || '').toUpperCase();
    if (!sym) continue;
    if (!alertsBySym.has(sym)) alertsBySym.set(sym, []);
    alertsBySym.get(sym)!.push(a);
  }

  return Array.from(bySym.values()).map((base) => {
    const symAlerts = alertsBySym.get(base.symbol) || [];
    const sorted = [...symAlerts].sort((a, b) => (b.utcTimestampMs || 0) - (a.utcTimestampMs || 0));
    return {
      ...base,
      hasLiveData: activeSet.has(base.symbol),
      alertCount: symAlerts.length,
      highCount: symAlerts.filter((x) => x.severity === 'HIGH').length,
      latestAlert: sorted[0] || null
    };
  });
});

const enabledSymbolCount = computed(() => {
  if (!form.enabled) return 0;
  if (scopeMode.value === 'all') return allInstrumentRows.value.length;
  return form.monitoredSymbols.length;
});

const activeHighCount = computed(() =>
  store.activeLiveAlerts.filter((a) => a.severity === 'HIGH').length
);

const filteredInstrumentRows = computed(() => {
  const kw = symSearch.value.trim().toUpperCase();
  return allInstrumentRows.value.filter((row) => {
    if (kw && !row.symbol.includes(kw)) return false;
    if (assetFilter.value !== 'ALL' && row.assetClass !== assetFilter.value) return false;
    if (onlyEnabledRows.value && !isRowEnabled(row.symbol)) return false;
    return true;
  });
});

const logSymbolOptions = computed(() => {
  const set = new Set<string>();
  allInstrumentRows.value.forEach((r) => set.add(r.symbol));
  store.liveAlerts.forEach((a) => {
    if (a?.symbol) set.add(String(a.symbol).toUpperCase());
  });
  return Array.from(set);
});

const filteredAlertLog = computed(() => {
  const source = logOnlyMonitored.value ? store.activeLiveAlerts : store.liveAlerts;
  const kw = logKeyword.value.trim().toLowerCase();
  return source.filter((a) => {
    if (logSym.value !== 'ALL' && a.symbol !== logSym.value) return false;
    if (logTf.value !== 'ALL' && a.timeframe !== logTf.value) return false;
    if (logSev.value !== 'ALL' && a.severity !== logSev.value) return false;
    if (logCat.value !== 'ALL' && a.category !== logCat.value) return false;
    if (kw) {
      const hay = `${a.title || ''} ${a.message || ''} ${a.symbol || ''}`.toLowerCase();
      if (!hay.includes(kw)) return false;
    }
    return true;
  });
});

function isRowEnabled(symbol: string): boolean {
  if (scopeMode.value === 'all') return true;
  return form.monitoredSymbols.includes(symbol);
}

function toggleSymbol(symbol: string, enabled: boolean) {
  const sym = symbol.toUpperCase();
  if (scopeMode.value === 'all') {
    if (!enabled) {
      scopeMode.value = 'custom';
      form.monitoredSymbols = allInstrumentRows.value
        .map((r) => r.symbol)
        .filter((s) => s !== sym);
    }
    return;
  }
  const idx = form.monitoredSymbols.indexOf(sym);
  if (enabled && idx === -1) {
    form.monitoredSymbols.push(sym);
  } else if (!enabled && idx !== -1) {
    form.monitoredSymbols.splice(idx, 1);
  }
}

function onScopeModeChange(mode: string | number | boolean | undefined) {
  if (mode === 'all') {
    form.monitoredSymbols = [];
  } else if (form.monitoredSymbols.length === 0) {
    form.monitoredSymbols = store.activeSymbols.length > 0
      ? [...store.activeSymbols]
      : allInstrumentRows.value.map((r) => r.symbol);
  }
}

function selectAllSymbols() {
  scopeMode.value = 'all';
  form.monitoredSymbols = [];
}

function selectActiveDataSymbols() {
  const syms = store.activeSymbols.length > 0
    ? store.activeSymbols.map((s) => s.toUpperCase())
    : allInstrumentRows.value.map((r) => r.symbol);
  scopeMode.value = 'custom';
  form.monitoredSymbols = [...new Set(syms)];
}

function selectByAssetClass(assetClass: string) {
  const matched = allInstrumentRows.value
    .filter((r) => r.assetClass === assetClass)
    .map((r) => r.symbol);
  scopeMode.value = 'custom';
  form.monitoredSymbols = matched;
}

function clearSelectedSymbols() {
  scopeMode.value = 'custom';
  form.monitoredSymbols = [];
}

function inspectSymbolAlerts(symbol: string) {
  logSym.value = symbol;
  if (!store.isSymbolAlertEnabled(symbol)) {
    logOnlyMonitored.value = false;
  }
  activeTab.value = 'history';
}

function openChart(sym: string, tf: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = tf;
  void router.push('/chart');
}

function hydrateForm(alerts: AlertConfig | Partial<AlertFormState> | null | undefined) {
  if (!alerts) return;
  form.enabled = alerts.enabled !== false;
  form.cooldownSec = typeof alerts.cooldownSec === 'number' ? alerts.cooldownSec : 300;
  form.minSeverity = alerts.minSeverity || 'INFO';
  form.monitoredSymbols = Array.isArray(alerts.monitoredSymbols)
    ? alerts.monitoredSymbols.map((s) => String(s).toUpperCase())
    : [];
  form.monitoredTimeframes = Array.isArray(alerts.monitoredTimeframes)
    ? [...alerts.monitoredTimeframes]
    : ['MICRO', 'M5', 'M15', 'M30', 'H1', 'H4'];
  form.enableEmaCross = alerts.enableEmaCross !== false;
  form.enableMacdCross = alerts.enableMacdCross !== false;
  form.enableRsiExtreme = alerts.enableRsiExtreme !== false;
  form.enableKdjCross = alerts.enableKdjCross !== false;
  form.enableBollBreakout = alerts.enableBollBreakout !== false;
  form.enableBollSqueeze = alerts.enableBollSqueeze !== false;
  form.enablePocBreakout = alerts.enablePocBreakout !== false;
  form.enableVolumeSpike = alerts.enableVolumeSpike !== false;
  form.enableAlpharsixResonance = alerts.enableAlpharsixResonance !== false;
  form.enableCapitalBomb = alerts.enableCapitalBomb !== false;
  form.enableKeyLevelBreakout = alerts.enableKeyLevelBreakout !== false;
  form.enableLiquiditySweep = alerts.enableLiquiditySweep !== false;
  form.keyLevelMinStrength = typeof alerts.keyLevelMinStrength === 'number' ? alerts.keyLevelMinStrength : 45;
  form.quietHoursEnabled = Boolean(alerts.quietHoursEnabled);
  form.quietHoursStartBjt = typeof alerts.quietHoursStartBjt === 'number' ? alerts.quietHoursStartBjt : 1;
  form.quietHoursEndBjt = typeof alerts.quietHoursEndBjt === 'number' ? alerts.quietHoursEndBjt : 7;
  form.quietHoursAllowHigh = alerts.quietHoursAllowHigh !== false;
  form.webhookEnabled = Boolean(alerts.webhookEnabled);
  form.webhookUrl = typeof alerts.webhookUrl === 'string' ? alerts.webhookUrl : '';

  scopeMode.value = form.monitoredSymbols.length === 0 ? 'all' : 'custom';
  savedSnapshot.value = JSON.stringify(buildNormalizedPayload());
}

async function loadAlertConfig() {
  try {
    await store.refreshAlertConfig();
    if (store.alertConfig) {
      hydrateForm(store.alertConfig);
    } else {
      savedSnapshot.value = JSON.stringify(buildNormalizedPayload());
    }
  } catch {
    savedSnapshot.value = JSON.stringify(buildNormalizedPayload());
  }
}

async function saveConfig(andSync: boolean) {
  if (form.enabled && scopeMode.value === 'custom' && form.monitoredSymbols.length === 0) {
    ElMessage.warning('指定品种模式下请至少勾选 1 个提醒品种；如需暂停全部提醒，请关闭右上角「启用消息提醒」总开关');
    return;
  }
  if (andSync) savingAndSyncing.value = true;
  else saving.value = true;

  try {
    const payload = buildNormalizedPayload();
    const res = await store.saveAlertConfig(payload);
    hydrateForm(res.alerts || payload);
    const symSummary = payload.monitoredSymbols.length === 0
      ? '全部品种'
      : `${payload.monitoredSymbols.length} 个指定品种 (${payload.monitoredSymbols.join(', ')})`;
    ElMessage.success(`消息提醒配置已保存：${payload.enabled ? symSummary : '已暂停全部提醒'}`);
    if (andSync) {
      await store.syncFreeApiNow();
    }
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${getAlertErrorMessage(e)}`);
  } finally {
    saving.value = false;
    savingAndSyncing.value = false;
  }
}

async function loadWebhookChannelsSummary() {
  try {
    const res = await apiRequest<{ webhooks?: { channels?: WebhookChannelSummary[] } }>('/external-sources/overview');
    webhookChannels.value = Array.isArray(res?.webhooks?.channels) ? res.webhooks.channels : [];
  } catch {
    webhookChannels.value = [];
  }
}

async function setAlertLifecycle(alertId: string, status: 'ACKNOWLEDGED' | 'DISMISSED') {
  try {
    await store.ackAlerts([alertId], status);
    ElMessage.success(status === 'ACKNOWLEDGED' ? '已确认该条提醒' : '已忽略该条提醒');
  } catch (e: unknown) {
    ElMessage.error(getAlertErrorMessage(e, '状态更新失败'));
  }
}

function openCreateCustomRule() {
  customAlertDialogRef.value?.open({});
}

function openEditCustomRule(row: CustomAlertRuleItem) {
  customAlertDialogRef.value?.open(row);
}

async function toggleCustomRule(row: CustomAlertRuleItem, enabled: boolean) {
  try {
    await apiRequest(`/alerts/custom/${encodeURIComponent(row.id)}`, 'PUT', { ...row, enabled });
    await store.refreshCustomAlerts();
  } catch (e: unknown) {
    ElMessage.error(getAlertErrorMessage(e, '切换失败'));
  }
}

async function removeCustomRule(id: string) {
  try {
    await apiRequest(`/alerts/custom/${encodeURIComponent(id)}`, 'DELETE');
    ElMessage.success('自定义预警规则已删除');
    await store.refreshCustomAlerts();
  } catch (e: unknown) {
    ElMessage.error(getAlertErrorMessage(e, '删除失败'));
  }
}

onMounted(async () => {
  if (store.instruments.length === 0) {
    await store.refreshInstruments();
  }
  await Promise.all([loadAlertConfig(), store.refreshCustomAlerts(), loadWebhookChannelsSummary()]);
});
</script>

<style scoped>
.scope-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 11px 14px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 11px;
  margin-bottom: 12px;
}
.scope-left { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.scope-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.scope-lbl { font-size: 12.5px; color: var(--text-primary); font-weight: 600; }

.filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.hint-text { font-size: 12px; color: var(--text-tertiary); }

.selected-tags-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 12px;
  padding: 9px 12px;
  background: var(--tint-blue);
  border: 1px dashed var(--tint-blue-border);
  border-radius: 10px;
}

.latest-brief { display: flex; align-items: center; flex-wrap: wrap; font-size: 12px; }
.cfg-section-hdr {
  font-size: 13px;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 10px;
}
</style>
