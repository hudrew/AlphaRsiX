<template>
  <div class="page-section">
    <AdminPageHeader
      :title="activeTab === 'radar' ? '跨品种雷达' : '状态矩阵'"
      :subtitle="activeTab === 'radar' ? '全市场多品种强弱对比、机会清晰度评分与相关性过滤' : '多品种 × 全 8 周期实时行情状态与批次时间轴回放'"
      :icon="activeTab === 'radar' ? 'Aim' : 'Grid'"
    >
      <template #actions>
        <el-radio-group v-model="activeTab" size="small">
          <el-radio-button value="matrix">状态矩阵</el-radio-button>
          <el-radio-button value="radar">跨品种雷达</el-radio-button>
        </el-radio-group>
      </template>
    </AdminPageHeader>

    <template v-if="activeTab === 'matrix'">
    <el-card shadow="never">
      <div class="playback-row">
        <el-radio-group v-model="viewMode" size="small" @change="onModeChange">
          <el-radio-button value="LIVE">● LIVE 实时趋势</el-radio-button>
          <el-radio-button value="REPLAY">⏱ 当前批次时间轴</el-radio-button>
        </el-radio-group>

        <template v-if="viewMode === 'LIVE'">
          <div class="live-status-bar">
            <el-tag v-if="store.liveDatasetRefreshFailed" type="warning" effect="dark" size="small" role="status">
              {{ store.manifest ? '看板刷新失败 · 显示上次成功快照' : '看板刷新失败 · 尚无可用快照' }}
            </el-tag>
            <el-tag v-else-if="store.manifest" type="info" effect="dark" size="small">行情批次已加载（含未收盘预览）</el-tag>
            <el-tag v-else type="info" effect="dark" size="small">等待 LIVE 快照</el-tag>
            <el-tag v-if="(store.dataSourcesState?.activeSource?.status ?? store.sysStatus?.activeKlineSource?.status) === 'STALE'" type="warning" size="small">
              行情源报告数据已过时
            </el-tag>
            <span class="mono live-ts">
              快照发布时间: {{ store.lastLiveSyncUtcMs ? formatBjt(store.lastLiveSyncUtcMs) + ' (UTC+8)' : '--' }}
            </span>
            <el-tag v-if="unavailable.length" type="warning" size="small">
              本轮未更新：{{ unavailable.join('、') }}
            </el-tag>
            <el-button size="small" type="success" plain :loading="store.syncingLive" @click="store.syncFreeApiNow()">
              立即拉取最新行情
            </el-button>
          </div>
        </template>

        <template v-else>
          <div class="playback-btns">
            <el-button size="small" @click="stepFrame(-1)">⏮</el-button>
            <el-button size="small" type="primary" @click="togglePlay">
              {{ playing ? '⏸ 暂停回放' : '▶ 播放回放' }}
            </el-button>
            <el-button size="small" @click="stepFrame(1)">⏭</el-button>
            <el-select v-model="speedMs" size="small" style="width: 100px">
              <el-option label="1x 速度" :value="600" />
              <el-option label="2.5x 速度" :value="250" />
              <el-option label="6x 速度" :value="100" />
            </el-select>
          </div>

          <div class="slider-box">
            <el-slider v-model="frameIdx" :min="0" :max="Math.max(0, frames.length - 1)" :show-tooltip="false" />
            <div class="slider-meta mono">
              <span>UTC: {{ currentFrame ? currentFrame.utcIso.replace('T', ' ').slice(0, 19) : '--' }}</span>
              <span>Frame {{ frames.length ? frameIdx + 1 : 0 }} / {{ frames.length }}</span>
            </div>
          </div>
        </template>

        <div class="legend-row">
          <span v-for="(label, code) in ALPHARSIX_CN" :key="code" class="lg" :class="`reg-tag-${code}`">{{ label }}</span>
        </div>
      </div>
    </el-card>

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">
            {{ viewMode === 'LIVE' ? '多品种 × 8 周期实时行情趋势矩阵（点击任意周期直达 K 线图）' : '多品种 × 8 周期当前批次时间轴（历史归档请从顶部打开）' }}
          </span>
          <span class="matrix-hint">▲看涨 / ▼看跌 / —中性 · 悬停单元格查看 R_ATR / ER / ADX / CHOP / BOCPD 实时特征</span>
        </div>
      </template>

      <el-empty v-if="!hasMatrixData" description="暂无全景矩阵数据，请点击顶栏「立即同步实时行情」" />
      <div v-else class="matrix-scroll">
        <table class="matrix-tbl">
          <thead>
            <tr>
              <th>品种 / 最新价</th>
              <th v-for="tf in TFS" :key="tf">{{ tfLabel(tf) }}</th>
              <th>多空共振</th>
              <th>执行风控与趋势结论</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="symMeta in symbols" :key="symMeta.symbol">
              <td class="sym-td">
                <div class="sym-head">
                  <b>{{ symMeta.symbol }}</b>
                  <span class="sym-price mono">{{ formatPrice(snapOf(symMeta.symbol)?.mid, symMeta.pipSize) }}</span>
                </div>
                <div class="sym-sub mono">
                  {{ snapOf(symMeta.symbol)?.utcMs ? formatBjt(snapOf(symMeta.symbol).utcMs).slice(6, 14) : '--' }} BJT ·
                  {{ snapOf(symMeta.symbol)?.spreadPips ?? '--' }}p
                </div>
                <MarketFeedBadge v-if="viewMode === 'LIVE'" :now-ms="feedClock"
                  :quote="store.manifest?.marketDataBySymbol?.[symMeta.symbol]"
                  :threshold="store.manifest?.marketDataMaxStaleSec" />
              </td>

              <td v-for="tf in TFS" :key="tf" class="cell-td">
                <el-tooltip
                  v-if="stateOf(symMeta.symbol, tf)"
                  placement="top"
                  effect="dark"
                >
                  <template #content>
                    <div class="mono" style="line-height: 1.55">
                      <div>
                        <b>{{ symMeta.symbol }} · {{ tfLabel(tf) }}</b>
                        ({{ ALPHARSIX_CN[stateOf(symMeta.symbol, tf).alpharsix] || stateOf(symMeta.symbol, tf).alpharsix }} /
                        {{ DIR_CN[stateOf(symMeta.symbol, tf).dir] || stateOf(symMeta.symbol, tf).dir }})
                      </div>
                      <div>预热: {{ stateOf(symMeta.symbol, tf).warmup ? '已完成' : '预热中' }} | 口径: {{ stateOf(symMeta.symbol, tf).barConfirmed === false ? '盘中实时预览' : '已收盘确认' }}</div>
                      <div>R_ATR: {{ stateOf(symMeta.symbol, tf).atrRatio }} | volPct: {{ Math.round(stateOf(symMeta.symbol, tf).volPct * 100) }}%</div>
                      <div>ER: {{ stateOf(symMeta.symbol, tf).er }} | Pos: {{ stateOf(symMeta.symbol, tf).pos }}</div>
                      <div>ADX: {{ stateOf(symMeta.symbol, tf).adx ?? 'NA' }} | CHOP: {{ stateOf(symMeta.symbol, tf).chop ?? 'NA' }}</div>
                      <div>{{ tf === 'MICRO' ? 'BOCPD P_cp' : 'Wick W3' }}: {{ stateOf(symMeta.symbol, tf).extra }}</div>
                      <div>Reason: {{ stateOf(symMeta.symbol, tf).reason }}</div>
                    </div>
                  </template>
                  <div
                    class="tf-box"
                    :class="[
                      `reg-tag-${stateOf(symMeta.symbol, tf).alpharsix}`,
                      { provisional: stateOf(symMeta.symbol, tf).barConfirmed === false }
                    ]"
                    @click="openChart(symMeta.symbol, tf)"
                  >
                    <div class="tf-main">
                      <span :class="`dir-${stateOf(symMeta.symbol, tf).dir}`">
                        {{ DIR_ICON[stateOf(symMeta.symbol, tf).dir] || '—' }}
                      </span>
                      {{ ALPHARSIX_CN[stateOf(symMeta.symbol, tf).alpharsix] || stateOf(symMeta.symbol, tf).alpharsix }}
                    </div>
                    <div class="tf-sub mono">
                      {{ DIR_CN[stateOf(symMeta.symbol, tf).dir] || '中性' }} ·
                      {{ Math.round(stateOf(symMeta.symbol, tf).conf * 100) }}% ·
                      {{ durationLabel(snapNowMs(symMeta.symbol), stateOf(symMeta.symbol, tf).sinceMs) }}
                    </div>
                  </div>
                </el-tooltip>
                <div v-else class="tf-empty mono">--</div>
              </td>

              <td class="align-td mono" :style="{ color: alignColor(snapOf(symMeta.symbol)?.overallAlignmentScore) }">
                <div class="align-val">{{ formatSigned(snapOf(symMeta.symbol)?.overallAlignmentScore) }}</div>
                <div class="tf-sub">
                  L1:{{ snapOf(symMeta.symbol)?.microAlignmentScore ?? 0 }} L3:{{ snapOf(symMeta.symbol)?.macroAlignmentScore ?? 0 }}
                </div>
              </td>

              <td class="risk-td">
                <el-tag
                  size="small"
                  effect="dark"
                  :type="snapOf(symMeta.symbol)?.executionHaltActive ? 'danger' : 'success'"
                >
                  {{ snapOf(symMeta.symbol)?.executionHaltActive ? `熔断: ${snapOf(symMeta.symbol)?.haltReason}` : '执行正常' }}
                </el-tag>
                <el-tag v-if="snapOf(symMeta.symbol) && snapOf(symMeta.symbol)?.tickProvenance !== 'REAL_MT5_TICKS'" size="small" type="warning">
                  {{ snapOf(symMeta.symbol)?.microDegradedReason === 'SYNTHETIC_M1_TICKS'
                    ? 'MICRO：M1 合成 Tick' : 'MICRO：Tick 来源未验证' }}
                </el-tag>
                <div class="risk-summary">{{ snapOf(symMeta.symbol)?.summaryBadge }}</div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </el-card>
    </template>

    <CrossSymbolRadarPanel v-else :compact="false" :max-opportunities="8" />
  </div>
</template>

<script setup lang="ts">
defineOptions({ name: 'MatrixView' });
import MarketFeedBadge from '@/components/MarketFeedBadge.vue';
import { usePolling } from '@/composables/usePolling';
import type { MarketFeedQuote } from '@/utils/marketFeed';
import { useCopilotPageContext } from '@/composables/useCopilotPageContext';
import { ref, computed, watch, onUnmounted } from 'vue';
import { useRouter } from 'vue-router';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { TFS, tfLabel, DIR_ICON, DIR_CN, ALPHARSIX_CN, formatBjt } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import CrossSymbolRadarPanel from '@/components/CrossSymbolRadarPanel.vue';
import type { ManifestSymbolEntry } from '@/types/alpharsix';

interface MatrixTfState {
  alpharsix: string;
  dir: string;
  warmup?: boolean;
  barConfirmed?: boolean;
  atrRatio?: number;
  volPct: number;
  er?: number;
  pos?: number;
  adx?: number | null;
  chop?: number | null;
  extra?: number | string;
  reason?: string;
  conf: number;
  sinceMs: number;
  [key: string]: unknown;
}

interface MatrixSymbolSnapshot {
  mid?: number;
  utcMs?: number;
  spreadPips?: number;
  states?: Record<string, MatrixTfState>;
  overallAlignmentScore?: number;
  microAlignmentScore?: number;
  macroAlignmentScore?: number;
  executionHaltActive?: boolean;
  haltReason?: string;
  tickProvenance?: string;
  microDegradedReason?: string;
  summaryBadge?: string;
  [key: string]: unknown;
}

interface MatrixFrame {
  utcIso: string;
  utcMs?: number;
  symbols?: Record<string, MatrixSymbolSnapshot>;
  [key: string]: unknown;
}

const router = useRouter();
const store = useAlpharsixStore();
const feedClock = ref(Date.now());
usePolling(() => { feedClock.value = Date.now(); }, 5_000, { immediate: false });
const unavailable = computed(() => Object.entries<MarketFeedQuote>(store.manifest?.marketDataBySymbol || {})
  .filter(([, item]) => ['STALE', 'INVALID_TIMESTAMP', 'UNAVAILABLE'].includes(item.status))
  .map(([symbol]) => symbol));
const { activeTab } = useUrlTab(['matrix', 'radar'] as const, 'matrix');

const viewMode = ref<'LIVE' | 'REPLAY'>('LIVE');
const frameIdx = ref(0);
const playing = ref(false);
const speedMs = ref(250);
let timer: number | null = null;

const frames = computed<MatrixFrame[]>(() => (store.matrixData?.frames || []) as MatrixFrame[]);
const latestBySymbol = computed<Record<string, MatrixSymbolSnapshot>>(
  () => (store.matrixData?.latestBySymbol || {}) as Record<string, MatrixSymbolSnapshot>
);
const symbols = computed<ManifestSymbolEntry[]>(() => store.manifest?.symbols || []);
useCopilotPageContext('matrix', () => {
  if (viewMode.value !== 'LIVE' || activeTab.value !== 'matrix') return;
  const primary = symbols.value.find(item => item.symbol === store.selectedChartSymbol) || symbols.value[0];
  return primary ? {symbol: primary.symbol,timeframe:store.selectedChartTf} : undefined;
});
const currentFrame = computed(() => frames.value[frameIdx.value] || null);

const hasMatrixData = computed(() => {
  if (viewMode.value === 'LIVE') {
    return Object.keys(latestBySymbol.value).length > 0 || Boolean(currentFrame.value);
  }
  return Boolean(currentFrame.value);
});

watch(frames, (list) => {
  if (list.length > 0 && !playing.value) {
    frameIdx.value = list.length - 1;
  }
}, { immediate: true });

function onModeChange() {
  if (viewMode.value === 'LIVE' && playing.value) {
    togglePlay();
  }
}

function snapOf(sym: string) {
  if (viewMode.value === 'LIVE' && latestBySymbol.value[sym]) {
    return latestBySymbol.value[sym];
  }
  return currentFrame.value?.symbols?.[sym];
}

function snapNowMs(sym: string) {
  const s = snapOf(sym);
  return s?.utcMs || currentFrame.value?.utcMs || Date.now();
}

function stateOf(sym: string, tf: string) {
  return snapOf(sym)?.states?.[tf];
}

function formatPrice(mid?: number, pipSize?: number) {
  if (mid == null) return '--';
  return Number(mid).toFixed((pipSize ?? 0.0001) >= 0.01 ? 2 : 5);
}

function formatSigned(v?: number) {
  if (v == null) return '0';
  return v > 0 ? `+${v}` : String(v);
}

function alignColor(v?: number) {
  if ((v ?? 0) >= 35) return 'var(--apple-green)';
  if ((v ?? 0) <= -35) return 'var(--apple-red)';
  return 'var(--text-secondary)';
}

function durationLabel(nowMs: number, sinceMs: number) {
  if (!sinceMs) return '0m';
  const m = Math.max(0, Math.floor((nowMs - sinceMs) / 60000));
  return m >= 60 ? `${Math.floor(m / 60)}h${m % 60}m` : `${m}m`;
}

function stepFrame(delta: number) {
  if (!frames.value.length) return;
  frameIdx.value = Math.max(0, Math.min(frames.value.length - 1, frameIdx.value + delta));
}

function togglePlay() {
  if (playing.value) {
    if (timer) clearInterval(timer);
    timer = null;
    playing.value = false;
    return;
  }
  if (!frames.value.length) return;
  if (frameIdx.value >= frames.value.length - 1) frameIdx.value = 0;
  playing.value = true;
  timer = window.setInterval(() => {
    if (frameIdx.value >= frames.value.length - 1) {
      togglePlay();
      return;
    }
    frameIdx.value++;
  }, speedMs.value);
}

onUnmounted(() => {
  if (timer) clearInterval(timer);
});

function openChart(sym: string, tf: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = tf;
  router.push('/chart');
}
</script>

<style scoped>
.playback-row { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.live-status-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; flex: 1; }
.live-ts { font-size: 12px; color: var(--text-secondary); }
.playback-btns { display: flex; align-items: center; gap: 6px; }
.slider-box { flex: 1; min-width: 240px; }
.slider-meta { display: flex; justify-content: space-between; font-size: 11px; color: var(--text-tertiary); margin-top: -6px; }
.legend-row { display: flex; gap: 6px; flex-wrap: wrap; margin-left: auto; }
.lg { font-size: 11px; padding: 3px 9px; border-radius: 7px; font-weight: 600; }
.matrix-hint { font-size: 12px; color: var(--text-tertiary); }

.matrix-scroll { overflow-x: auto; }
.matrix-tbl { width: 100%; border-collapse: separate; border-spacing: 6px; }
.matrix-tbl th {
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 600;
  padding: 8px 6px;
  border-radius: 9px;
}
.sym-td {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 8px 11px;
  min-width: 148px;
}
.sym-head { display: flex; justify-content: space-between; align-items: baseline; gap: 6px; color: var(--text-primary); }
.sym-price { font-size: 12.5px; color: var(--apple-blue); font-weight: 600; }
.sym-sub { font-size: 10.5px; color: var(--text-tertiary); margin-top: 3px; }
.cell-td { padding: 0; }
.tf-box {
  position: relative;
  border-radius: 10px;
  padding: 8px 7px;
  text-align: center;
  cursor: pointer;
  min-width: 94px;
  transition: transform 0.14s ease, box-shadow 0.14s ease, filter 0.14s ease;
}
.tf-box.provisional::after {
  content: '';
  position: absolute;
  top: 5px;
  right: 5px;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
  opacity: 0.7;
}
.tf-box:hover {
  transform: translateY(-1px);
  box-shadow: 0 0 0 1.5px var(--apple-blue);
}
.tf-empty {
  text-align: center;
  color: var(--text-tertiary);
  padding: 11px 6px;
  background: var(--bg-subtle);
  border-radius: 10px;
}
.tf-main { font-size: 12px; font-weight: 600; white-space: nowrap; }
.tf-sub { font-size: 10px; opacity: 0.85; margin-top: 2px; white-space: nowrap; }
.dir-BULLISH { color: var(--apple-green); }
.dir-BEARISH { color: var(--apple-red); }
.dir-NEUTRAL { color: var(--text-secondary); }
.align-td {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  text-align: center;
  font-weight: 700;
  min-width: 88px;
  padding: 6px;
}
.align-val { font-size: 15px; }
.risk-td {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 7px 11px;
  min-width: 210px;
}
.risk-summary { font-size: 11.5px; color: var(--text-secondary); margin-top: 4px; }
</style>
