<template>
  <div class="ticker-bar">
    <div class="ticker-left">
      <el-select
        :model-value="symbol"
        size="small"
        class="sym-select"
        style="width: 118px"
        @update:model-value="(v: string) => $emit('update:symbol', v)"
      >
        <el-option v-for="s in activeSymbols" :key="s" :label="s" :value="s" />
      </el-select>

      <div class="price-block mono">
        <span class="big-price" :class="priceChangeClass">
          {{ Number.isFinite(latestBar?.c) ? formatPrice(latestBar!.c, priceDecimals) : '—' }}
        </span>
        <div class="range-move">
          <span class="pct-pill" :class="priceChangeClass">
            已加载区间 {{ priceChangePct == null ? '—' : (priceChangePct >= 0 ? '+' : '') + priceChangePct.toFixed(2) + '%' }}
          </span>
          <span v-if="loadedRange" class="range-time">{{ loadedRange }}</span>
        </div>
      </div>

      <div class="ticker-stats mono">
        <div class="stat-item">
          <span class="st-lbl">区间最高</span>
          <span class="st-val">{{ sessionHigh != null ? formatPrice(sessionHigh, priceDecimals) : '--' }}</span>
        </div>
        <div class="stat-item">
          <span class="st-lbl">区间最低</span>
          <span class="st-val">{{ sessionLow != null ? formatPrice(sessionLow, priceDecimals) : '--' }}</span>
        </div>
        <div class="stat-item">
          <span class="st-lbl">筹码 POC</span>
          <span class="st-val" :style="{ color: accentGold }">
            {{ vpPocPrice != null ? formatPrice(vpPocPrice, priceDecimals) : '--' }}
          </span>
        </div>
        <div class="stat-item">
          <span class="st-lbl">RSI(14)</span>
          <span class="st-val" :style="{ color: rsiColor }">
            {{ latestBar?.rsi != null ? latestBar.rsi.toFixed(1) : '--' }}
          </span>
        </div>
        <div class="stat-item">
          <span class="st-lbl">当前状态</span>
          <span v-if="latestBar" class="st-badge" :class="`reg-tag-${latestBar.alpharsix}`">
            {{ (latestBar.dir && DIR_ICON[latestBar.dir]) || '' }}
            {{ (latestBar.alpharsix && (ALPHARSIX_CN[latestBar.alpharsix] || latestBar.alpharsix)) || '' }}
          </span>
          <span v-else class="st-val">--</span>
        </div>
        <div class="stat-item">
          <span class="st-lbl">8周期共振</span>
          <span class="st-val" :style="{ color: alignColor }">
            {{ overallAlignmentScore != null ? (overallAlignmentScore > 0 ? `+${overallAlignmentScore}` : overallAlignmentScore) : '--' }}
          </span>
        </div>
      </div>
    </div>

    <div class="ticker-right">
      <button
        v-if="isGoldChart && !isFullscreen"
        type="button"
        class="ct-btn"
        :class="{ active: showCrossAssets }"
        :aria-expanded="showCrossAssets"
        title="展开或折叠黄金关联行情"
        @click="$emit('toggle-cross-assets')"
      >
        {{ showCrossAssets ? '收起关联行情' : '黄金关联行情' }}
      </button>
      <button
        v-if="!isFullscreen"
        type="button"
        class="ct-btn"
        :class="{ active: showMacroBar }"
        :aria-expanded="showMacroBar"
        title="展开或折叠跨资产宏观风向条"
        @click="$emit('toggle-macro-bar')"
      >
        {{ showMacroBar ? '收起宏观' : '宏观风向' }}
      </button>
      <el-button size="small" @click="$emit('open-multi-tf')">多周期同屏</el-button>
      <el-button v-if="apiOnline" size="small" @click="$emit('open-notes')">
        复盘标注{{ notesCount ? ` (${notesCount})` : '' }}
      </el-button>
      <el-button
        v-if="apiOnline"
        size="small"
        :type="pickingAlertPrice ? 'primary' : 'default'"
        :disabled="!latestBar || !chartBatchCurrent"
        @click="$emit('toggle-alert-pick')"
      >
        {{ pickingAlertPrice ? '点击主图选择价格' : '设置价位预警' }}
      </el-button>
      <el-button
        size="small"
        class="apple-ai-btn"
        :loading="diagnosing"
        :disabled="!chartBatchCurrent"
        @click="$emit('run-diagnose')"
      >
        ✦ AI 诊断{{ pinnedBar ? ` (${formatBjtShort(pinnedBar.t)})` : '' }}
      </el-button>
      <button
        type="button"
        class="ct-btn"
        :title="chartCanvasDark ? '切换 K 线画布为霜白浅色' : '恢复 K 线画布为深空黑'"
        @click="$emit('toggle-canvas-dark')"
      >
        {{ chartCanvasDark ? '深空黑' : '霜白图' }}
      </button>
      <button type="button" class="ct-btn" title="导出当前 K 线复盘高清 PNG 图" @click="$emit('export-png')">
        导出PNG
      </button>
      <button type="button" class="ct-btn" @click="$emit('toggle-fullscreen')">
        {{ isFullscreen ? '退出全屏' : '全屏' }}
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ALPHARSIX_CN, DIR_ICON } from '@/api/client';
import type { ChartBarItem } from '@/components/chart/chartTypes';
import { formatBjtShort, formatPrice } from '@/components/chart/chartViewHelpers';

defineProps<{
  symbol: string;
  activeSymbols: string[];
  latestBar: ChartBarItem | null;
  pinnedBar: ChartBarItem | null;
  priceChangePct: number | null;
  priceChangeClass: string;
  loadedRange: string;
  sessionHigh: number | null;
  sessionLow: number | null;
  vpPocPrice: number | null;
  overallAlignmentScore: number | null;
  priceDecimals: number;
  accentGold: string;
  rsiColor: string;
  alignColor: string;
  isGoldChart: boolean;
  isFullscreen: boolean;
  showCrossAssets: boolean;
  showMacroBar: boolean;
  apiOnline: boolean;
  notesCount: number;
  pickingAlertPrice: boolean;
  chartBatchCurrent: boolean;
  diagnosing: boolean;
  chartCanvasDark: boolean;
}>();

defineEmits<{
  'update:symbol': [value: string];
  'toggle-cross-assets': [];
  'toggle-macro-bar': [];
  'open-multi-tf': [];
  'open-notes': [];
  'toggle-alert-pick': [];
  'run-diagnose': [];
  'toggle-canvas-dark': [];
  'export-png': [];
  'toggle-fullscreen': [];
}>();
</script>

<style scoped>
.ticker-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  background: var(--ct-bar);
  border-bottom: 1px solid var(--ct-border);
  flex-wrap: wrap;
}
.ticker-left { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.ticker-right { display: flex; align-items: center; gap: 7px; flex-wrap: wrap; min-width: 0; }

.price-block { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.range-move { display: flex; flex-direction: column; align-items: flex-start; gap: 2px; }
.range-time { color: var(--ct-muted); font-size: 10.5px; line-height: 1.35; }
.big-price { font-size: 21px; font-weight: 700; letter-spacing: -0.02em; }
.pct-pill { font-size: 11.5px; font-weight: 600; padding: 2px 7px; border-radius: 6px; }
.up { color: var(--ct-up); }
.down { color: var(--ct-down); }
.pct-pill.up { background: var(--ct-up-bg); }
.pct-pill.down { background: var(--ct-down-bg); }

.ticker-stats { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; }
.stat-item { display: flex; flex-direction: column; gap: 1px; }
.st-lbl { font-size: 10.5px; color: var(--ct-muted); }
.st-val { font-size: 12.5px; color: var(--ct-text); font-weight: 600; }
.st-badge { font-size: 11px; padding: 1px 7px; border-radius: 6px; font-weight: 600; }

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

@media (max-width: 700px) {
  .ticker-bar { padding-inline: 8px; }
  .ticker-right :deep(.el-button + .el-button) { margin-left: 0; }
}
</style>
