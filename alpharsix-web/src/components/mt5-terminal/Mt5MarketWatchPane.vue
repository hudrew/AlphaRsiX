<template>
  <div class="mw-pane">
    <div class="pane-hdr">
      <span class="pane-title">市场报价 (Market Watch)</span>
      <span class="pane-badge mono">{{ rows.length }}</span>
    </div>

    <div class="mw-col-head mono">
      <span>品种</span>
      <span class="r">净手数</span>
      <span class="r">浮盈</span>
    </div>

    <div class="mw-list">
      <div v-if="rows.length === 0" class="pane-empty">暂无活跃品种</div>
      <button
        v-for="item in rows"
        :key="item.symbol"
        type="button"
        class="mw-row"
        :class="{ active: selectedSymbol === item.symbol }"
        @click="$emit('select-symbol', selectedSymbol === item.symbol ? 'ALL' : item.symbol)"
      >
        <div class="mw-sym-col">
          <span class="mw-sym mono">{{ item.symbol }}</span>
          <span
            v-if="item.microRegime"
            class="mw-regime"
            :class="`reg-${item.microRegime}`"
          >
            {{ item.microLabel }}
          </span>
        </div>
        <span class="mw-lots mono r">
          {{ item.netLots === 0 ? '0.00' : `${item.netLots > 0 ? '+' : ''}${item.netLots.toFixed(2)}` }}
        </span>
        <span
          class="mw-pnl mono r"
          :class="item.floatingPnl > 0 ? 'pos' : item.floatingPnl < 0 ? 'neg' : 'muted'"
        >
          {{ item.hasExposure ? formatSigned(item.floatingPnl) : '--' }}
        </span>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { ALPHARSIX_CN } from '@/api/client';
import type { Mt5SymbolExposure, Mt5TradingStrategy } from '@/components/mt5/types';

const props = defineProps<{
  strategies: Mt5TradingStrategy[];
  symbolExposure: Mt5SymbolExposure[];
  selectedSymbol: string;
}>();

defineEmits<{
  (e: 'select-symbol', symbol: string): void;
}>();

interface WatchRow {
  symbol: string;
  microRegime: string;
  microLabel: string;
  netLots: number;
  floatingPnl: number;
  hasExposure: boolean;
}

const rows = computed<WatchRow[]>(() => {
  const map = new Map<string, WatchRow>();
  for (const st of props.strategies || []) {
    const sym = String(st.symbol || '').trim();
    if (!sym) continue;
    const micro = st.symbolAlpharsixs?.MICRO?.alpharsix || st.symbolAlpharsixs?.M15?.alpharsix || '';
    if (!map.has(sym)) {
      map.set(sym, {
        symbol: sym,
        microRegime: micro,
        microLabel: micro ? (ALPHARSIX_CN[micro] || micro) : '',
        netLots: 0,
        floatingPnl: 0,
        hasExposure: false,
      });
    }
  }
  for (const ex of props.symbolExposure || []) {
    const sym = String(ex.symbol || '').trim();
    if (!sym) continue;
    const existing = map.get(sym);
    if (existing) {
      existing.netLots = Number(ex.netLots || 0);
      existing.floatingPnl = Number(ex.floatingPnl || 0);
      existing.hasExposure = true;
    } else {
      map.set(sym, {
        symbol: sym,
        microRegime: '',
        microLabel: '',
        netLots: Number(ex.netLots || 0),
        floatingPnl: Number(ex.floatingPnl || 0),
        hasExposure: true,
      });
    }
  }
  return Array.from(map.values());
});

function formatSigned(v: number): string {
  const abs = Math.abs(v).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  return `${v >= 0 ? '+' : '-'}${abs}`;
}
</script>

<style scoped>
.mw-pane {
  display: flex;
  flex-direction: column;
  min-height: 0;
  flex: 1 1 42%;
  border-bottom: 1px solid var(--border-strong);
  overflow: hidden;
}

.pane-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  height: 28px;
  padding: 0 10px;
  background: var(--bg-card-2);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}

.pane-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-primary);
  letter-spacing: 0.2px;
}

.pane-badge {
  font-size: 10.5px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--bg-subtle);
  color: var(--text-secondary);
}

.mw-col-head {
  display: grid;
  grid-template-columns: 1.35fr 0.75fr 0.9fr;
  gap: 4px;
  padding: 4px 10px;
  font-size: 10.5px;
  color: var(--text-tertiary);
  background: var(--bg-subtle);
  border-bottom: 1px solid var(--border-hairline);
  flex-shrink: 0;
}

.mw-list {
  flex: 1;
  overflow-y: auto;
  min-height: 0;
}

.pane-empty {
  padding: 18px 10px;
  text-align: center;
  font-size: 12px;
  color: var(--text-tertiary);
}

.mw-row {
  display: grid;
  grid-template-columns: 1.35fr 0.75fr 0.9fr;
  align-items: center;
  gap: 4px;
  width: 100%;
  padding: 5px 10px;
  border: 0;
  border-bottom: 1px solid var(--border-hairline);
  background: transparent;
  color: var(--text-primary);
  cursor: pointer;
  text-align: left;
  font-size: 12px;
  transition: background 0.12s;
}
.mw-row:hover {
  background: var(--bg-hover);
}
.mw-row.active {
  background: var(--bg-active);
}

.mw-sym-col {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.mw-sym {
  font-weight: 600;
  font-size: 12px;
  color: var(--text-primary);
}

.mw-regime {
  font-size: 10px;
  line-height: 1.2;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.mw-regime.reg-HALT {
  color: var(--apple-red);
  font-weight: 600;
}
.mw-regime.reg-HIGH_VOL_TREND {
  color: var(--apple-green);
}
.mw-regime.reg-HIGH_VOL_CHOP {
  color: var(--apple-orange);
}

.mw-lots {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.mw-pnl {
  font-size: 11.5px;
  font-weight: 600;
}
.pos {
  color: var(--apple-green);
}
.neg {
  color: var(--apple-red);
}
.muted {
  color: var(--text-tertiary);
}
.r {
  text-align: right;
}
.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-variant-numeric: tabular-nums;
}
</style>
