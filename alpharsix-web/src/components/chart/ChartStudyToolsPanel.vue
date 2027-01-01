<template>
  <div class="chart-tools">
    <button
      class="ct-btn"
      type="button"
      :aria-expanded="open"
      @click="$emit('update:open', !open)"
    >
      研究图层与绘图
    </button>
    <div v-show="open" class="chart-tools-panel">
      <div class="study-actions">
        <span>关键价位</span>
        <button
          v-for="item in LEVEL_CHOICES"
          :key="item.key"
          type="button"
          class="pill-toggle"
          :class="{ on: levelGroups[item.key] }"
          :aria-pressed="levelGroups[item.key]"
          :disabled="cleanChart"
          @click="$emit('toggle-level', item.key)"
        >
          {{ item.label }}
        </button>
        <button
          class="pill-toggle"
          type="button"
          :aria-pressed="showConfluence"
          :disabled="cleanChart"
          @click="$emit('update:showConfluence', !showConfluence)"
        >
          共振依据
        </button>
        <button class="pill-toggle" type="button" @click="$emit('apply-short-study')">
          应用黄金短线（不保存）
        </button>
      </div>
      <div v-if="LEVEL_CHOICES.some((item) => levelGroups[item.key])" class="study-meta">
        <span v-if="!shownStudyLevels.length">当前批次暂无所选的有效参考价位。</span>
        <template v-else>
          <span>该批次已知价位（按已观测 K 线统计），仅作当前参考</span>
          <span
            v-for="row in shownStudyLevels"
            :key="row.id"
            :title="`${row.source} · ${formatBjt(row.periodStartUtcMs)} 至 ${formatBjt(row.periodEndUtcMs)} BJT`"
          >
            {{ row.label }} {{ formatP(row.price) }}{{ row.state === 'IN_PROGRESS' ? '（进行中）' : '' }}
            <template v-if="latestBar && Number.isFinite(latestBar.c)">
              · 距 {{ formatP(Math.abs(row.price - latestBar.c)) }}
            </template>
          </span>
        </template>
      </div>
      <div v-if="showConfluence" class="study-meta">
        共振区依据（该批次）
        <span v-if="!confluenceDetails.length">—</span>
        <span v-for="(zone, i) in confluenceDetails" :key="i">{{ zone }}</span>
      </div>
      <div class="study-actions">
        <span>收盘形态</span>
        <button
          v-for="item in PATTERN_CHOICES"
          :key="item.key"
          type="button"
          class="pill-toggle"
          :class="{ on: patternGroups[item.key] }"
          :aria-pressed="patternGroups[item.key]"
          :disabled="cleanChart"
          @click="$emit('toggle-pattern', item.key)"
        >
          {{ item.label }}
        </button>
        <button
          type="button"
          class="pill-toggle"
          :aria-pressed="trendLineStudy"
          :disabled="cleanChart"
          @click="$emit('update:trendLineStudy', !trendLineStudy)"
        >
          Supertrend
        </button>
        <button
          type="button"
          class="pill-toggle"
          :aria-pressed="keltnerStudy"
          :disabled="cleanChart"
          @click="$emit('update:keltnerStudy', !keltnerStudy)"
        >
          肯特纳通道
        </button>
      </div>
      <p v-if="PATTERN_CHOICES.some((item) => patternGroups[item.key])" class="study-meta" role="status">
        只按已收盘数据确认，图上最多显示最近 24 处。形态、结构和背离不是交易信号。
      </p>
      <div class="study-actions">
        <label>
          量价来源
          <select
            :value="weightBasis"
            aria-label="量价来源"
            @change="onWeightBasisChange"
          >
            <option value="REAL_VOLUME">核验成交量</option>
            <option value="TICK_PROXY">核验报价次数（代理）</option>
          </select>
        </label>
        <label>
          筹码分布
          <select
            :value="profileScope"
            aria-label="筹码分布范围"
            @change="onProfileScopeChange"
          >
            <option value="none">不叠加</option>
            <option value="visible">可见区域</option>
            <option value="selected">手选区间</option>
          </select>
        </label>
        <template v-if="profileScope === 'selected'">
          <button
            type="button"
            class="pill-toggle"
            :disabled="!pinnedBar || !chartBatchCurrent"
            @click="$emit('select-profile-point', 'from')"
          >
            选中 K 线为起点
          </button>
          <button
            type="button"
            class="pill-toggle"
            :disabled="!pinnedBar || !chartBatchCurrent"
            @click="$emit('select-profile-point', 'to')"
          >
            选中 K 线为终点
          </button>
        </template>
        <label>
          锚定均价
          <select
            :value="vwapAnchorKind"
            aria-label="锚定均价"
            @change="onVwapAnchorChange"
          >
            <option value="none">不叠加</option>
            <option value="WEEKLY">UTC 周初</option>
            <option value="MONTHLY">UTC 月初</option>
            <option value="MANUAL">手选锚点</option>
          </select>
        </label>
        <button
          v-if="vwapAnchorKind === 'MANUAL'"
          type="button"
          class="pill-toggle"
          :disabled="!pinnedBar || !chartBatchCurrent"
          @click="pinnedBar && $emit('set-manual-vwap', pinnedBar.t)"
        >
          选中 K 线为锚点
        </button>
        <button
          type="button"
          class="pill-toggle"
          :aria-pressed="showActivity"
          @click="$emit('update:showActivity', !showActivity)"
        >
          量能活动
        </button>
      </div>
      <div class="study-meta">
        <span v-if="profileScope !== 'none'">
          区间筹码：{{
            selectedProfile?.status === 'READY' && selectedProfile.poc != null && selectedProfile.val != null && selectedProfile.vah != null
              ? `近似 POC ${formatP(selectedProfile.poc)} · VAL ${formatP(selectedProfile.val)} · VAH ${formatP(selectedProfile.vah)}`
              : formatVolumeToolReason(
                  selectedProfile?.reason,
                  profileScope === 'selected' ? '请在图上选起点、终点' : '未取得可用区间'
                )
          }}
        </span>
        <span v-if="vwapAnchorKind !== 'none'">
          锚定均价：{{
            selectedVwap?.status === 'READY' && selectedVwap.anchorUtcMs != null
              ? `${formatBjt(selectedVwap.anchorUtcMs)} BJT 起算 · ${weightBasis === 'TICK_PROXY' ? '报价次数加权代理' : '成交量加权'}`
              : formatVolumeToolReason(selectedVwap?.reason, '请先选锚点或等待合格数据')
          }}
        </span>
        <span v-if="showActivity">
          量能活动：{{
            selectedActivity?.status === 'READY' && selectedActivity.ratio != null
              ? `${selectedActivity.ratio.toFixed(2)}× 前 20 根中位数（不是主力资金流）`
              : formatVolumeToolReason(selectedActivity?.reason, '无合格来源')
          }}
        </span>
      </div>
      <ChartDrawingToolbar
        ref="drawingToolbarRef"
        :symbol="symbol"
        :timeframe="timeframe"
        :disabled="drawingDisabled"
        @change="(next: ChartDrawing[]) => $emit('drawings-change', next)"
        @capture="(val: boolean) => $emit('drawing-capture', val)"
      />
      <div v-if="isGoldChart" class="study-meta">
        原生双边报价：{{ nativeState.status === 'UNAVAILABLE' ? '未接入可验证的实时来源' : '不可用' }} · 点差 — · 5 秒位移 — · 10 秒位移 —
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue';
import { formatBjt } from '@/api/client';
import ChartDrawingToolbar from '@/components/chart/ChartDrawingToolbar.vue';
import { formatVolumeToolReason, type ChartBarItem } from '@/components/chart/chartTypes';
import { formatPrice } from '@/components/chart/chartViewHelpers';
import type { NativeQuoteDiagnostics } from '@/components/chart/nativeQuoteDiagnostics';
import type { PriceActionCategory } from '@/components/chart/priceAction';
import type { StudyLevel, StudyLevelGroup } from '@/components/chart/referenceStudyLevels';
import type { ChartDrawing, ChartDrawingPoint } from '@/utils/chartDrawings';
import type {
  ActivityRatio,
  AnchoredVwap,
  RangeVolumeProfile,
  VolumeBasis,
  VwapAnchor
} from '@/utils/chartVolumeTools';

const LEVEL_CHOICES: ReadonlyArray<{ key: StudyLevelGroup; label: string }> = [
  { key: 'day', label: '前日高低收' },
  { key: 'week', label: '前周／前月' },
  { key: 'session', label: '亚欧美盘' }
];

const PATTERN_CHOICES: ReadonlyArray<{ key: PriceActionCategory; label: string }> = [
  { key: 'candles', label: 'Pin Bar／孕线／吞没' },
  { key: 'structure', label: '结构突破／扫回' },
  { key: 'breakout', label: '突破回踩' },
  { key: 'divergence', label: 'RSI／MACD 背离' }
];

const props = defineProps<{
  open: boolean;
  cleanChart: boolean;
  chartBatchCurrent: boolean;
  drawingDisabled: boolean;
  symbol: string;
  timeframe: string;
  isGoldChart: boolean;
  priceDecimals: number;
  latestBar: ChartBarItem | null;
  pinnedBar: ChartBarItem | null;
  levelGroups: Record<StudyLevelGroup, boolean>;
  shownStudyLevels: StudyLevel[];
  showConfluence: boolean;
  confluenceDetails: string[];
  patternGroups: Record<PriceActionCategory, boolean>;
  trendLineStudy: boolean;
  keltnerStudy: boolean;
  weightBasis: VolumeBasis;
  profileScope: 'none' | 'visible' | 'selected';
  vwapAnchorKind: VwapAnchor['kind'] | 'none';
  showActivity: boolean;
  selectedProfile: RangeVolumeProfile | null;
  selectedVwap: AnchoredVwap | null;
  selectedActivity: ActivityRatio | null;
  nativeState: NativeQuoteDiagnostics;
}>();

const emit = defineEmits<{
  'update:open': [v: boolean];
  'toggle-level': [group: StudyLevelGroup];
  'update:showConfluence': [v: boolean];
  'apply-short-study': [];
  'toggle-pattern': [category: PriceActionCategory];
  'update:trendLineStudy': [v: boolean];
  'update:keltnerStudy': [v: boolean];
  'update:weightBasis': [v: VolumeBasis];
  'update:profileScope': [v: 'none' | 'visible' | 'selected'];
  'select-profile-point': [which: 'from' | 'to'];
  'update:vwapAnchorKind': [v: VwapAnchor['kind'] | 'none'];
  'set-manual-vwap': [utcMs: number];
  'update:showActivity': [v: boolean];
  'drawings-change': [next: ChartDrawing[]];
  'drawing-capture': [active: boolean];
}>();

const drawingToolbarRef = ref<InstanceType<typeof ChartDrawingToolbar> | null>(null);
const formatP = (v: number) => formatPrice(v, props.priceDecimals);

function onWeightBasisChange(event: Event) {
  const val = (event.target as HTMLSelectElement).value as VolumeBasis;
  emit('update:weightBasis', val);
}

function onProfileScopeChange(event: Event) {
  const val = (event.target as HTMLSelectElement).value as 'none' | 'visible' | 'selected';
  emit('update:profileScope', val);
}

function onVwapAnchorChange(event: Event) {
  const val = (event.target as HTMLSelectElement).value as VwapAnchor['kind'] | 'none';
  emit('update:vwapAnchorKind', val);
}

function cancelDrawing() {
  drawingToolbarRef.value?.cancel();
}

function addDrawingPoint(point: ChartDrawingPoint): boolean {
  return drawingToolbarRef.value?.addPoint(point) ?? false;
}

defineExpose({ cancelDrawing, addDrawingPoint });
</script>

<style scoped>
.chart-tools {
  padding: 7px 12px;
  border-top: 1px solid var(--ct-border);
  color: var(--ct-text);
}
.chart-tools-panel {
  margin-top: 8px;
  display: grid;
  gap: 8px;
}
.study-actions,
.study-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px 9px;
}
.study-actions label {
  font-size: 11px;
  color: var(--ct-muted);
}
.study-actions select {
  background: var(--ct-bar);
  color: var(--ct-text);
  border: 1px solid var(--ct-border);
  padding: 4px;
  border-radius: 4px;
}
.study-actions > span {
  color: var(--ct-muted);
  font-size: 11px;
}
.study-meta {
  color: var(--ct-dim);
  font-size: 11px;
  margin: 0;
}
.ct-btn {
  height: 26px;
  padding: 0 10px;
  border-radius: 7px;
  background: var(--ct-surface);
  border: 1px solid var(--ct-border);
  color: var(--ct-dim);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.14s ease;
}
.ct-btn:hover {
  background: var(--ct-surface-hover);
  color: var(--ct-text);
}
.pill-toggle {
  background: var(--ct-surface);
  border: 1px solid transparent;
  color: var(--ct-muted);
  font-size: 11px;
  font-weight: 500;
  padding: 3px 8px;
  border-radius: 7px;
  cursor: pointer;
  transition: all 0.14s ease;
}
.pill-toggle:hover {
  background: var(--ct-surface-hover);
  color: var(--ct-text);
}
.pill-toggle:disabled {
  opacity: 0.55;
  cursor: default;
}
.pill-toggle.on {
  background: var(--ct-gold-bg);
  border-color: var(--ct-gold-border);
  color: var(--ct-gold);
  font-weight: 600;
}
</style>
