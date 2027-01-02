<template>
  <!-- Fixed Top-Left Live OHLC + Overlay HUD -->
  <div v-if="displayBar" class="ohlc-hud mono" :style="{ top: visibleOverlays.ribbon ? '48px' : '10px' }">
    <div class="hud-line">
      <span class="hud-time">{{ formatBjt(displayBar.t) }} BJT</span>
      <span>开 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.o) }}</b></span>
      <span>高 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.h) }}</b></span>
      <span>低 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.l) }}</b></span>
      <span>收 <b :class="barDirClass(displayBar)">{{ formatP(displayBar.c) }}</b></span>
      <span>涨跌 <b :class="barDirClass(displayBar)">{{ formatBarDelta(displayBar) }}</b></span>
      <span>振幅 <b class="hud-dim">{{ formatBarAmp(displayBar) }}</b></span>
      <span
        class="hud-reg"
        :style="{ color: (displayBar.alpharsix && palette.alpharsixSolid[displayBar.alpharsix]) || palette.axisLabel }"
      >
        {{ (displayBar.dir && DIR_ICON[displayBar.dir]) || '' }}
        {{ (displayBar.alpharsix && (ALPHARSIX_CN[displayBar.alpharsix] || displayBar.alpharsix)) || '' }}
        {{ Math.round((displayBar.conf ?? 0) * 100) }}%
      </span>
    </div>

    <div class="hud-line sub-hud">
      <template v-if="visibleOverlays.ema">
        <span :style="{ color: palette.accentGold }">EMA9: {{ formatOpt(displayBar.ema9) }}</span>
        <span :style="{ color: palette.accentPurple }">EMA21: {{ formatOpt(displayBar.ema21) }}</span>
        <span :style="{ color: palette.accentBlue }">EMA55: {{ formatOpt(displayBar.ema55) }}</span>
        <span :style="{ color: palette.accentGray }">EMA200: {{ formatOpt(displayBar.ema200) }}</span>
      </template>
      <template v-if="visibleOverlays.boll">
        <span class="hud-sep">|</span>
        <span :style="{ color: palette.accentOrange }">BOLL UP: {{ formatOpt(displayBar.bollUp) }}</span>
        <span :style="{ color: palette.accentGold }">MID: {{ formatOpt(displayBar.bollMid) }}</span>
        <span :style="{ color: palette.accentOrange }">DN: {{ formatOpt(displayBar.bollLow) }}</span>
      </template>
      <template v-if="visibleOverlays.vwap">
        <span class="hud-sep">|</span>
        <span :style="{ color: palette.accentTeal }">VWAP: {{ formatOpt(displayBar.vwap) }}</span>
      </template>
      <template v-if="visibleOverlays.vpvr && vpData">
        <span class="hud-sep">|</span>
        <span :style="{ color: palette.accentGold }">POC: {{ vpData.pocPrice != null ? formatP(vpData.pocPrice) : '--' }}</span>
        <span :style="{ color: palette.accentGray }">
          VA: [{{ typeof vpData.valPrice === 'number' ? formatP(vpData.valPrice) : '--' }},
          {{ typeof vpData.vahPrice === 'number' ? formatP(vpData.vahPrice) : '--' }}]
        </span>
      </template>
      <template v-if="visibleOverlays.keyLevels && keyLevelsData?.bullBearPivot">
        <span class="hud-sep">|</span>
        <span :style="{ color: palette.accentPurple }">分水岭: {{ formatP(keyLevelsData.bullBearPivot) }}</span>
      </template>
      <template v-if="displayBar.bombDir && displayBar.bombDir !== 'NONE'">
        <span class="hud-sep">|</span>
        <span :style="{ color: displayBar.bombDir === 'BULLISH' ? palette.up : palette.down, fontWeight: 700 }">
          ⚡{{ displayBar.bombReason }}
        </span>
      </template>
      <span v-if="!hasAnyOverlay && subMode === 'NONE'" class="hud-hint">
        纯裸 K (0 指标) · 点击工具栏「指标 fx」按需叠加
      </span>
      <span v-else class="hud-hint">滚轮缩放 · 拖拽平移 · 双击复位 · 单击锁K线</span>
    </div>
  </div>

  <!-- Sub-Chart Floating Label Strip (hidden when subMode === 'NONE') -->
  <div v-if="displayBar && subMode !== 'NONE'" class="sub-hud-bar mono">
    <template v-if="subMode === 'MACD'">
      <span class="sub-title">MACD(12,26,9)</span>
      <span :style="{ color: palette.accentGold }">DIF: {{ formatDec(displayBar.macd, 5) }}</span>
      <span :style="{ color: palette.accentPurple }">DEA: {{ formatDec(displayBar.macdSig, 5) }}</span>
      <span :style="{ color: (displayBar.macdHist ?? 0) >= 0 ? palette.up : palette.down }">
        HIST: {{ formatDec(displayBar.macdHist, 5) }}
      </span>
    </template>
    <template v-else-if="subMode === 'RSI'">
      <span class="sub-title">RSI(14)</span>
      <span :style="{ color: rsiColor(displayBar.rsi ?? undefined) }">RSI14: {{ formatDec(displayBar.rsi, 2) }}</span>
      <span :style="{ color: palette.down }">超买 &gt; 70</span>
      <span :style="{ color: palette.up }">超卖 &lt; 30</span>
    </template>
    <template v-else-if="subMode === 'KDJ'">
      <span class="sub-title">KDJ(9,3,3)</span>
      <span :style="{ color: palette.accentGold }">K: {{ formatDec(displayBar.kdjK, 2) }}</span>
      <span :style="{ color: palette.accentBlue }">D: {{ formatDec(displayBar.kdjD, 2) }}</span>
      <span :style="{ color: palette.accentPurple }">J: {{ formatDec(displayBar.kdjJ, 2) }}</span>
    </template>
    <template v-else-if="subMode === 'VOL'">
      <span class="sub-title">VOL 成交量</span>
      <span :class="barDirClass(displayBar)">量: {{ formatDec(displayBar.vol, 1) }}</span>
      <span :style="{ color: palette.accentGold }">量比: {{ formatDec(displayBar.volRatio, 2) }}x</span>
    </template>
    <template v-else-if="subMode === 'ORDERFLOW'">
      <span class="sub-title">近似订单流 ({{ displayBar.ofMode || 'BAR_PROXY' }})</span>
      <span :style="{ color: (displayBar.ofDelta ?? 0) >= 0 ? palette.up : palette.down }">
        Delta: {{ formatDec(displayBar.ofDelta, 1) }}
      </span>
      <span :style="{ color: palette.accentGold }">日内 CVD: {{ formatDec(displayBar.ofCvd, 1) }}</span>
      <span :style="{ color: palette.accentBlue }">
        买压比: {{ displayBar.ofBuyRatio != null ? `${(displayBar.ofBuyRatio * 100).toFixed(0)}%` : '--' }}
      </span>
    </template>
    <template v-else-if="subMode === 'ATR'">
      <span class="sub-title">Wilder ATR(14)</span>
      <span>{{ formatDec(displayBar.atr14, 2) }} {{ isGoldChart ? 'USD／盎司' : '报价单位' }} · 当前已载入区间预热</span>
    </template>
    <template v-else>
      <span class="sub-title">量化状态特征</span>
      <span :style="{ color: palette.accentBlue }">R_ATR: {{ displayBar.atrRatio }}</span>
      <span :style="{ color: palette.up }">ER: {{ displayBar.er }}</span>
      <span :style="{ color: palette.accentGold }">ADX: {{ displayBar.adx ?? '--' }}</span>
      <span :style="{ color: palette.accentOrange }">CHOP: {{ displayBar.chop ?? '--' }}</span>
      <span :style="{ color: palette.accentPurple }">
        {{ selectedTimeframe === 'MICRO' ? 'BOCPD' : 'Wick' }}: {{ displayBar.extra }}
      </span>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { ALPHARSIX_CN, DIR_ICON, formatBjt } from '@/api/client';
import type { ChartVpData } from '@/components/chart/buildUnifiedChartOption';
import type { ChartBarItem } from '@/components/chart/chartTypes';
import {
  barDirectionClass,
  formatBarAmplitude,
  formatBarDeltaValue,
  formatDecimal,
  formatOptionalPrice,
  formatPrice,
  resolveRsiColor,
  type ChartOhlcBar
} from '@/components/chart/chartViewHelpers';
import type { KeyLevelsSnapshotDto } from '@/components/chart/keyLevelsOverlay';
import type { OverlayKey, SubMode } from '@/config/chartIndicators';
import type { ChartPalette } from '@/styles/chartTheme';

const props = defineProps<{
  displayBar: ChartBarItem | null;
  visibleOverlays: Record<OverlayKey, boolean>;
  subMode: SubMode;
  palette: ChartPalette;
  priceDecimals: number;
  vpData: ChartVpData | null;
  keyLevelsData: KeyLevelsSnapshotDto | null;
  isGoldChart: boolean;
  selectedTimeframe: string;
}>();

const hasAnyOverlay = computed(() =>
  Object.values(props.visibleOverlays).some(Boolean)
);
const formatP = (v: number) => formatPrice(v, props.priceDecimals);
const formatOpt = (v: number | null | undefined) => formatOptionalPrice(v, props.priceDecimals);
const formatDec = (v: number | null | undefined, d: number) => formatDecimal(v, d);
const barDirClass = (b: ChartOhlcBar) => barDirectionClass(b);
const formatBarDelta = (b: ChartOhlcBar) => formatBarDeltaValue(b, props.priceDecimals);
const formatBarAmp = (b: ChartOhlcBar) => formatBarAmplitude(b);
const rsiColor = (v: number | undefined) => resolveRsiColor(v, props.palette);
</script>

<style scoped>
.ohlc-hud {
  position: absolute;
  left: 14px;
  right: 84px;
  z-index: 10;
  pointer-events: none;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.hud-line {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--ct-muted);
  background: var(--ct-hud-bg);
  backdrop-filter: blur(8px);
  -webkit-backdrop-filter: blur(8px);
  padding: 2px 8px;
  border-radius: 6px;
  width: fit-content;
  max-width: 100%;
}
.hud-time {
  color: var(--ct-text);
  font-weight: 600;
}
.hud-dim {
  color: var(--ct-dim);
}
.hud-reg {
  font-weight: 700;
}
.sub-hud {
  font-size: 11px;
}
.hud-sep {
  color: var(--ct-border);
}
.hud-hint {
  margin-left: 8px;
  font-size: 10.5px;
  color: var(--ct-muted);
  opacity: 0.78;
}
.sub-hud-bar {
  position: absolute;
  left: 14px;
  top: 72%;
  z-index: 10;
  pointer-events: none;
  display: inline-flex;
  align-items: center;
  gap: 12px;
  font-size: 11px;
  color: var(--ct-muted);
  background: var(--ct-hud-bg);
  backdrop-filter: blur(8px);
  -webkit-backdrop-filter: blur(8px);
  padding: 2px 8px;
  border-radius: 6px;
}
.sub-title {
  color: var(--ct-text);
  font-weight: 600;
}
.up {
  color: var(--ct-up);
}
.down {
  color: var(--ct-down);
}
.mono {
  font-family: "SF Mono", ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
