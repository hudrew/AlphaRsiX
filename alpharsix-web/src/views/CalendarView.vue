<template>
  <div class="page-section">
    <!-- 1. NEXT MAJOR GOLD EVENT COUNTDOWN BANNER -->
    <div v-if="activeTab !== 'news'" class="hero-banner" :class="heroToneClass">
      <div class="hero-left">
        <div class="hero-badges">
          <el-tag effect="dark" type="danger" size="small">宏观核心驱动日历</el-tag>
          <el-tag v-if="nextEvent" effect="dark" :type="sensitivityTagType(nextEvent.goldSensitivity)" size="small">
            {{ sensitivityLabel(nextEvent.goldSensitivity) }}
          </el-tag>
          <el-tag v-if="nextEvent" effect="plain" type="info" size="small">
            {{ categoryLabel(nextEvent.category) }} · {{ nextEvent.currency }}
          </el-tag>
          <el-tag v-if="isBlackoutNow" effect="dark" type="danger" size="small">
            正在黑窗熔断保护期内
          </el-tag>
        </div>
        <div class="hero-title">
          <template v-if="nextEvent">
            {{ nextEvent.eventName }}
          </template>
          <template v-else>
            暂无待公布高危财经事件 · 点击右侧「同步公网日历」或「生成月度非农·CPI日程」
          </template>
        </div>
        <div v-if="nextEvent" class="hero-sub mono">
          <span>北京时间 {{ formatBjtFull(nextEvent.eventUtcMs) }} BJT</span>
          <span>·</span>
          <span>UTC {{ formatUtc(nextEvent.eventUtcMs) }}</span>
          <span v-if="nextEvent.forecast">· 预期 <b>{{ nextEvent.forecast }}</b></span>
          <span v-if="nextEvent.previous">· 前值 {{ nextEvent.previous }}</span>
          <span>· 影响品种: {{ (nextEvent.affectedSymbols || []).slice(0, 6).join(', ') }}</span>
        </div>
      </div>

      <div class="hero-right">
        <div v-if="nextEvent" class="countdown-box mono">
          <div class="cd-lbl">{{ countdownLabel }}</div>
          <div class="cd-val">{{ countdownText }}</div>
        </div>
        <div class="hero-actions">
          <el-button size="small" plain @click="guideDrawerOpen = true">
            冲击规律手册
          </el-button>
          <el-button size="small" type="success" :loading="syncingFeed" @click="syncPublicFeed">
            同步公网日历
          </el-button>
          <el-button size="small" type="warning" plain :loading="seedingMacro" @click="seedMacroSchedule">
            生成非农/CPI日程
          </el-button>
          <el-button size="small" type="primary" @click="openCreateDialog()">
            + 新增大事件
          </el-button>
        </div>
      </div>
    </div>

    <!-- 2. KPI SUMMARY STRIP -->
    <div v-if="activeTab !== 'news'" class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">7日内重点高危事件</div>
        <div class="kpi-val" style="color: var(--apple-orange)">{{ upcoming7dGoldHighCount }}</div>
        <div class="kpi-sub">
          24小时内临近 {{ store.imminent24hGoldCount }} 条 · 总计 {{ store.calendarEvents.length }} 条日历记录
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">{{ selectedSymbol }} 技术面综合评分</div>
        <div class="kpi-val" :style="{ color: biasColor(outlook?.technicalBias) }">
          {{ outlook ? `${outlook.technicalBiasScore > 0 ? '+' : ''}${outlook.technicalBiasScore}` : '--' }}
        </div>
        <div class="kpi-sub">
          {{ outlook?.technicalBiasLabel || '等待指标数据同步' }}
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">8周期共振 / 蓄势收口</div>
        <div class="kpi-val" style="color: var(--apple-blue)">
          {{ outlook ? `${outlook.overallAlignmentScore > 0 ? '+' : ''}${outlook.overallAlignmentScore}` : '--' }}
          <span style="font-size: 13px; color: var(--apple-purple)">
            · {{ outlook?.squeezeTimeframes?.length || 0 }} 收口
          </span>
        </div>
        <div class="kpi-sub">
          <template v-if="outlook?.squeezeTimeframes?.length">
            BOLL收口: {{ outlook.squeezeTimeframes.join(', ') }}（变盘前兆）
          </template>
          <template v-else>
            超买 {{ outlook?.overboughtTimeframes?.length || 0 }} 周期 · 超卖 {{ outlook?.oversoldTimeframes?.length || 0 }} 周期
          </template>
        </div>
      </div>

      <div class="kpi-box">
        <div class="kpi-label">引擎黑窗联动保护</div>
        <div class="kpi-val" style="font-size: 17px; margin-top: 8px; color: var(--apple-green)">
          前 {{ Math.round((store.calendarMeta?.blackoutBeforeSec ?? 300) / 60) }}m / 后 {{ Math.round((store.calendarMeta?.blackoutAfterSec ?? 300) / 60) }}m
        </div>
        <div class="kpi-sub">
          自动同步至 <code class="mono">news_calendar.csv</code> · 黑窗期自动 HALT 静默假信号
        </div>
      </div>
    </div>

    <!-- 3. MAIN WORKSPACE TABS -->
    <el-card shadow="never" :class="{ 'news-calendar-card': activeTab === 'news' }">
      <el-tabs v-model="activeTab">
        <!-- TAB 1: FULL ECONOMIC CALENDAR & MAJOR EVENTS TABLE (DEFAULT) -->
        <el-tab-pane :label="`财经日历 (${filteredEvents.length})`" name="calendar" lazy>
          <CalendarEventsTableTab
            v-model:gold-only-filter="goldOnlyFilter"
            v-model:time-scope="timeScope"
            v-model:cat-filter="catFilter"
            v-model:imp-filter="impFilter"
            v-model:search-text="searchText"
            :events="filteredEvents"
            :now-ms="nowMs"
            @quick-actual="openQuickActual"
            @select-outlook="selectEventForOutlook"
            @run-ai-impact="runAiNewsImpact"
            @edit-event="openEditDialog"
            @remove-event="removeEvent"
          />
        </el-tab-pane>

        <!-- TAB 2: GOLD NEWS -->
        <el-tab-pane label="黄金资讯" name="news" lazy>
          <GoldNewsPanel v-if="activeTab === 'news'" />
        </el-tab-pane>

        <!-- TAB 3: INDICATOR x CALENDAR LINKAGE & PRE-EVENT OUTLOOK -->
        <el-tab-pane label="事件预判" name="outlook" lazy>
          <CalendarOutlookTab
            v-model:selected-symbol="selectedSymbol"
            v-model:selected-event-id="selectedEventId"
            :symbol-options="symbolOptions"
            :symbol-related-events="symbolRelatedEvents"
            :outlook="outlook"
            :ai-news-result="aiNewsResult"
            :ai-loading="aiLoading"
            :sim-form="simForm"
            @reload-outlook="loadOutlook()"
            @run-ai-impact="runAiNewsImpact"
            @run-manual-impact="runManualNewsImpact"
            @clear-ai-result="aiNewsResult = null"
            @jump-chart="jumpToChart"
            @open-radar="router.push({ path: '/indicators', query: { tab: 'radar' } })"
          />
        </el-tab-pane>
      </el-tabs>
    </el-card>

    <!-- IMPACT PLAYBOOK DRAWER (MOVED OUT OF PRIMARY TABS) -->
    <el-drawer
      v-model="guideDrawerOpen"
      title="重大事件冲击规律手册"
      size="min(680px, 92vw)"
    >
      <div class="guide-grid">
        <div v-for="p in CALENDAR_PRESETS" :key="p.key" class="guide-card">
          <div class="guide-top">
            <div>
              <span class="guide-name">{{ p.label }}</span>
              <el-tag size="small" effect="dark" type="danger" style="margin-left: 8px">{{ p.importance }}</el-tag>
            </div>
            <el-button size="small" type="primary" plain @click="guideDrawerOpen = false; openCreateDialog(p)">一键添加到日历</el-button>
          </div>
          <div class="guide-meta">
            <span>常规时间：{{ p.scheduleHint }}</span>
            <span>传导逻辑：{{ goldModeLabel(p.goldImpactMode) }}</span>
          </div>
          <div class="guide-desc">{{ p.notes }}</div>
        </div>
      </div>
    </el-drawer>

    <!-- CREATE / EDIT EVENT MODAL -->
    <CalendarEventDialog
      v-model:visible="dialogOpen"
      :editing-id="editingId"
      :saving-event="savingEvent"
      :presets="CALENDAR_PRESETS"
      :form="form"
      @apply-preset="applyPreset"
      @submit="submitEvent"
    />
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, onMounted, onUnmounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { usePolling } from '@/composables/usePolling';
import { createLatestRequestGuard } from '@/composables/latestRequest';
import { useUrlTab } from '@/composables/useUrlTab';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, formatUtc } from '@/api/client';
import type { CalendarEvent } from '@/types/alpharsix';
import GoldNewsPanel from '@/components/GoldNewsPanel.vue';
import CalendarOutlookTab from '@/components/calendar/CalendarOutlookTab.vue';
import CalendarEventsTableTab from '@/components/calendar/CalendarEventsTableTab.vue';
import CalendarEventDialog from '@/components/calendar/CalendarEventDialog.vue';
import {
  biasColor,
  bjtInputToUtcMs,
  CALENDAR_PRESETS,
  categoryLabel,
  errorMessageOf,
  formatBjtFull,
  goldModeLabel,
  sensitivityLabel,
  sensitivityTagType,
  toBjtInputString,
  type AiNewsImpactInput,
  type AiNewsImpactResult,
  type CalendarEventFormState,
  type CalendarOutlookData,
  type EventPreset,
  type ManualSimFormState
} from '@/components/calendar/calendarHelpers';

const route = useRoute();
const router = useRouter();
const store = useAlpharsixStore();

const guideDrawerOpen = ref(false);
const { activeTab } = useUrlTab(['calendar', 'news', 'outlook'] as const, 'calendar');
watch(
  () => route.query.tab,
  (raw) => {
    const val = Array.isArray(raw) ? raw[0] : raw;
    if (val === 'guide') {
      guideDrawerOpen.value = true;
      activeTab.value = 'calendar';
    }
  },
  { immediate: true }
);
const selectedSymbol = ref('XAUUSD');
const selectedEventId = ref('');
const outlook = ref<CalendarOutlookData | null>(null);
const aiNewsResult = ref<AiNewsImpactResult | null>(null);
const aiLoading = ref(false);
const simForm = reactive<ManualSimFormState>({
  currency: 'USD',
  eventName: 'US Non-Farm Payrolls (NFP)',
  actual: '',
  forecast: ''
});

const syncingFeed = ref(false);
const seedingMacro = ref(false);

const goldOnlyFilter = ref(true);
const timeScope = ref<'upcoming' | 'week' | 'all'>('upcoming');
const catFilter = ref('ALL');
const impFilter = ref('ALL');
const searchText = ref('');

const dialogOpen = ref(false);
const editingId = ref('');
const savingEvent = ref(false);
const form = reactive<CalendarEventFormState>({
  eventName: '',
  currency: 'USD',
  category: 'NFP',
  importance: 'HIGH',
  bjtDateTime: '',
  goldImpactMode: 'INVERSE_USD',
  previous: '',
  forecast: '',
  actual: '',
  notes: ''
});

const nowMs = ref(Date.now());
let tickTimer: number | null = null;

const symbolOptions = computed(() => {
  const set = new Set<string>(['XAUUSD']);
  store.activeSymbols.forEach((s) => set.add(s));
  store.instruments.forEach((i) => {
    if (i.symbol) set.add(i.symbol);
  });
  return Array.from(set);
});

const nextEvent = computed<CalendarEvent | null>(() => store.nextMajorGoldEvent);

const isBlackoutNow = computed(() => {
  const ev = nextEvent.value;
  if (!ev || typeof ev.blackoutStartUtcMs !== 'number' || typeof ev.blackoutEndUtcMs !== 'number') return false;
  return nowMs.value >= ev.blackoutStartUtcMs && nowMs.value <= ev.blackoutEndUtcMs;
});

const heroToneClass = computed(() => {
  if (isBlackoutNow.value) return 'hero-blackout';
  if (nextEvent.value && nextEvent.value.eventUtcMs - nowMs.value <= 86_400_000) return 'hero-imminent';
  return 'hero-normal';
});

const countdownLabel = computed(() => {
  if (!nextEvent.value) return '';
  if (isBlackoutNow.value) return '黑窗熔断保护中';
  return nextEvent.value.eventUtcMs >= nowMs.value ? '距离公布倒计时' : '已公布耗时';
});

const countdownText = computed(() => {
  if (!nextEvent.value) return '--';
  const diffSec = Math.floor(Math.abs(nextEvent.value.eventUtcMs - nowMs.value) / 1000);
  const d = Math.floor(diffSec / 86400);
  const h = Math.floor((diffSec % 86400) / 3600);
  const m = Math.floor((diffSec % 3600) / 60);
  const s = diffSec % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  return d > 0 ? `${d}天 ${pad(h)}:${pad(m)}:${pad(s)}` : `${pad(h)}:${pad(m)}:${pad(s)}`;
});

const upcoming7dGoldHighCount = computed(() => {
  const now = nowMs.value;
  return store.calendarEvents.filter(
    (e) =>
      Array.isArray(e.affectedSymbols) &&
      e.affectedSymbols.includes('XAUUSD') &&
      e.importance === 'HIGH' &&
      e.eventUtcMs >= now - 3600_000 &&
      e.eventUtcMs <= now + 7 * 86_400_000
  ).length;
});

const symbolRelatedEvents = computed(() => {
  const sym = selectedSymbol.value;
  return store.calendarEvents.filter(
    (e) => Array.isArray(e.affectedSymbols) && e.affectedSymbols.includes(sym)
  );
});

const filteredEvents = computed(() => {
  const now = nowMs.value;
  const q = searchText.value.trim().toLowerCase();
  return store.calendarEvents.filter((e) => {
    if (goldOnlyFilter.value && !(Array.isArray(e.affectedSymbols) && e.affectedSymbols.includes('XAUUSD'))) {
      return false;
    }
    if (timeScope.value === 'upcoming' && e.eventUtcMs < now - 14_400_000) return false;
    if (timeScope.value === 'week' && (e.eventUtcMs < now - 7 * 86_400_000 || e.eventUtcMs > now + 7 * 86_400_000)) {
      return false;
    }
    if (catFilter.value !== 'ALL' && e.category !== catFilter.value) return false;
    if (impFilter.value !== 'ALL' && e.importance !== impFilter.value) return false;
    if (q) {
      const hay = `${e.eventName || ''} ${e.currency || ''} ${e.category || ''} ${e.notes || ''}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    return true;
  });
});

const outlookRequests = createLatestRequestGuard();
async function loadOutlook(silent = false) {
  const current = outlookRequests.begin();
  try {
    const q = new URLSearchParams({ symbol: selectedSymbol.value });
    if (selectedEventId.value) q.set('eventId', selectedEventId.value);
    const next = await apiRequest<CalendarOutlookData>(`/calendar/outlook?${q.toString()}`);
    if (!current()) return;
    outlook.value = next;
    if (!selectedEventId.value && outlook.value?.targetEvent?.eventId) {
      selectedEventId.value = outlook.value.targetEvent.eventId;
    }
  } catch (e: unknown) {
    if (current() && !silent) ElMessage.error(`加载指标联动预判失败: ${errorMessageOf(e)}`);
  }
}

async function syncPublicFeed() {
  syncingFeed.value = true;
  try {
    const res = await apiRequest<{
      synced?: boolean;
      fetchedCount?: number;
      addedCount?: number;
      updatedCount?: number;
      totalCount?: number;
    }>('/calendar/sync', 'POST', { fallbackToSeed: true });
    await store.refreshCalendarEvents();
    await loadOutlook();
    if (res.synced) {
      ElMessage.success(`已同步公网财经日历（拉取 ${res.fetchedCount} 条 · 新增 ${res.addedCount} · 更新 ${res.updatedCount}）`);
    } else {
      ElMessage.warning(`公网日历暂不可达，已自动补齐标准月度宏观日程（总计 ${res.totalCount ?? store.calendarEvents.length} 条）`);
    }
  } catch (e: unknown) {
    ElMessage.error(`同步财经日历失败: ${errorMessageOf(e)}`);
  } finally {
    syncingFeed.value = false;
  }
}

async function seedMacroSchedule() {
  seedingMacro.value = true;
  try {
    const res = await apiRequest<{ addedCount?: number; totalCount?: number }>('/calendar/seed-macro', 'POST');
    await store.refreshCalendarEvents();
    await loadOutlook();
    ElMessage.success(`已生成/补齐当月及下月非农·CPI·FOMC·PCE日程（新增 ${res.addedCount} 条，共 ${res.totalCount} 条）`);
  } catch (e: unknown) {
    ElMessage.error(`生成日程失败: ${errorMessageOf(e)}`);
  } finally {
    seedingMacro.value = false;
  }
}

async function runAiNewsImpact(ev: AiNewsImpactInput | null | undefined) {
  if (!ev) return;
  aiLoading.value = true;
  try {
    aiNewsResult.value = await apiRequest<AiNewsImpactResult>('/ai/news-impact', 'POST', {
      symbol: selectedSymbol.value,
      currency: ev.currency || 'USD',
      country: ev.country || 'US',
      importance: ev.importance || 'HIGH',
      eventName: ev.eventName,
      eventUtcMs: ev.eventUtcMs,
      actual: ev.actual || '',
      forecast: ev.forecast || '',
      previous: ev.previous || ''
    });
    activeTab.value = 'outlook';
  } catch (e: unknown) {
    ElMessage.error(`AI 冲击评估失败: ${errorMessageOf(e)}`);
  } finally {
    aiLoading.value = false;
  }
}

async function runManualNewsImpact() {
  if (!simForm.eventName.trim()) {
    ElMessage.warning('请输入要评估的财经事件名称');
    return;
  }
  await runAiNewsImpact({
    currency: simForm.currency,
    eventName: simForm.eventName.trim(),
    actual: simForm.actual,
    forecast: simForm.forecast,
    importance: 'HIGH'
  });
}

function selectEventForOutlook(ev: CalendarEvent) {
  selectedEventId.value = ev.eventId || '';
  activeTab.value = 'outlook';
  void loadOutlook();
}

function jumpToChart(sym: string, tf: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = tf;
  void router.push('/chart');
}

function applyPreset(p: EventPreset) {
  form.eventName = p.eventName;
  form.currency = p.currency;
  form.category = p.category;
  form.importance = p.importance;
  form.goldImpactMode = p.goldImpactMode;
  form.forecast = p.forecast;
  form.previous = p.previous;
  form.notes = p.notes;
}

function openCreateDialog(preset?: EventPreset) {
  editingId.value = '';
  const defaultUtc = Date.now() + 24 * 3600_000;
  form.eventName = '';
  form.currency = 'USD';
  form.category = 'NFP';
  form.importance = 'HIGH';
  form.bjtDateTime = toBjtInputString(defaultUtc);
  form.goldImpactMode = 'INVERSE_USD';
  form.previous = '';
  form.forecast = '';
  form.actual = '';
  form.notes = '';
  if (preset) applyPreset(preset);
  dialogOpen.value = true;
}

function openEditDialog(ev: CalendarEvent) {
  editingId.value = ev.eventId || '';
  form.eventName = ev.eventName || '';
  form.currency = ev.currency || 'USD';
  form.category = String(ev.category || 'OTHER');
  form.importance = ev.importance || 'HIGH';
  form.bjtDateTime = toBjtInputString(ev.eventUtcMs);
  form.goldImpactMode = String(ev.goldImpactMode || 'INVERSE_USD');
  form.previous = ev.previous || '';
  form.forecast = ev.forecast || '';
  form.actual = ev.actual || '';
  form.notes = String(ev.notes || '');
  dialogOpen.value = true;
}

async function openQuickActual(ev: CalendarEvent) {
  if (!ev.eventId) return;
  try {
    const { value } = await ElMessageBox.prompt(
      `请输入「${ev.eventName}」公布实值（预期 ${ev.forecast || '--'}，前值 ${ev.previous || '--'}），录入后将自动判定利多/利空黄金并更新联动预判：`,
      '快捷录入公布实值',
      { inputPlaceholder: '例如 160K / 2.4% / 4.3%', confirmButtonText: '保存并判定', cancelButtonText: '取消' }
    );
    await apiRequest(`/calendar/events/${encodeURIComponent(ev.eventId)}`, 'PUT', {
      eventId: ev.eventId,
      eventUtcMs: ev.eventUtcMs,
      currency: ev.currency,
      country: ev.country,
      importance: ev.importance,
      eventName: ev.eventName,
      actual: String(value || '').trim(),
      forecast: ev.forecast || '',
      previous: ev.previous || '',
      category: ev.category,
      goldImpactMode: ev.goldImpactMode,
      source: 'MANUAL',
      notes: ev.notes || ''
    });
    ElMessage.success('已录入公布实值并自动计算黄金多空影响');
    await store.refreshCalendarEvents();
    selectedEventId.value = ev.eventId;
    await loadOutlook();
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(`录入失败: ${errorMessageOf(e)}`);
  }
}

async function submitEvent() {
  if (!form.eventName.trim()) {
    ElMessage.warning('请输入事件名称');
    return;
  }
  const utcMs = bjtInputToUtcMs(form.bjtDateTime);
  if (!Number.isFinite(utcMs)) {
    ElMessage.warning('请选择有效的北京时间');
    return;
  }
  savingEvent.value = true;
  try {
    const payload = {
      eventId: editingId.value || undefined,
      eventUtcMs: utcMs,
      currency: form.currency,
      importance: form.importance,
      eventName: form.eventName.trim(),
      actual: form.actual.trim(),
      forecast: form.forecast.trim(),
      previous: form.previous.trim(),
      category: form.category,
      goldImpactMode: form.goldImpactMode,
      source: 'MANUAL',
      notes: form.notes.trim()
    };
    if (editingId.value) {
      await apiRequest(`/calendar/events/${encodeURIComponent(editingId.value)}`, 'PUT', payload);
      ElMessage.success('财经事件已更新并写入 news_calendar.csv');
    } else {
      const res = await apiRequest<{ event?: { eventId?: string } }>('/calendar/events', 'POST', payload);
      ElMessage.success('已新增财经大事件并同步至引擎黑窗配置');
      if (res?.event?.eventId) selectedEventId.value = res.event.eventId;
    }
    dialogOpen.value = false;
    await store.refreshCalendarEvents();
    await loadOutlook();
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${errorMessageOf(e)}`);
  } finally {
    savingEvent.value = false;
  }
}

async function removeEvent(ev: CalendarEvent) {
  if (!ev.eventId) return;
  try {
    await ElMessageBox.confirm(`确认删除事件「${ev.eventName}」？`, '删除确认', { type: 'warning' });
    await apiRequest(`/calendar/events/${encodeURIComponent(ev.eventId)}`, 'DELETE');
    ElMessage.success('已删除事件');
    if (selectedEventId.value === ev.eventId) selectedEventId.value = '';
    await store.refreshCalendarEvents();
    await loadOutlook();
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(`删除失败: ${errorMessageOf(e)}`);
  }
}

watch(
  () => store.datasetVersion,
  () => {
    void loadOutlook();
  }
);

usePolling(async () => {
  if (activeTab.value === 'news' || !store.apiOnline || document.visibilityState === 'hidden') return;
  await store.refreshCalendarEvents();
  await loadOutlook(true);
}, 60_000, { immediate: false });

onMounted(async () => {
  tickTimer = window.setInterval(() => {
    nowMs.value = Date.now();
  }, 1000);
  if (activeTab.value !== 'news') {
    await store.refreshCalendarEvents();
    await loadOutlook();
  }
});

watch(activeTab, async (next, previous) => {
  if (previous !== 'news' || next === 'news') return;
  await store.refreshCalendarEvents();
  await loadOutlook();
});

onUnmounted(() => {
  outlookRequests.invalidate();
  if (tickTimer !== null) clearInterval(tickTimer);
});
</script>

<style scoped>
@media (max-width: 700px) {
  .news-calendar-card :deep(.el-card__body) { padding: 9px; }
}

.hero-banner {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-left: 4px solid var(--apple-orange);
  border-radius: 14px;
  box-shadow: var(--shadow-card);
  padding: 15px 20px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}
.hero-banner.hero-imminent {
  border-left-color: var(--apple-orange);
  background: linear-gradient(135deg, var(--tint-orange), var(--bg-card) 60%);
}
.hero-banner.hero-blackout {
  border-left-color: var(--apple-red);
  background: linear-gradient(135deg, var(--tint-red), var(--bg-card) 60%);
}
.hero-left { flex: 1; min-width: 300px; }
.hero-badges { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 6px; }
.hero-title { font-size: 16px; font-weight: 600; letter-spacing: -0.015em; color: var(--text-primary); margin-bottom: 4px; }
.hero-sub { font-size: 12px; color: var(--text-secondary); display: flex; gap: 8px; flex-wrap: wrap; }
.hero-right { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.countdown-box {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 11px;
  padding: 8px 15px;
  text-align: center;
  min-width: 148px;
}
.cd-lbl { font-size: 10.5px; color: var(--text-tertiary); }
.cd-val { font-size: 17px; font-weight: 700; color: var(--apple-orange); margin-top: 2px; }
.hero-actions { display: flex; gap: 8px; flex-wrap: wrap; }

.guide-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(360px, 1fr));
  gap: 12px;
}
.guide-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 15px;
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.guide-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.guide-name { font-size: 13.5px; font-weight: 600; color: var(--text-primary); }
.guide-meta { display: flex; gap: 12px; flex-wrap: wrap; font-size: 11.5px; color: var(--apple-orange); }
.guide-desc { font-size: 12px; color: var(--text-secondary); line-height: 1.55; }
</style>
