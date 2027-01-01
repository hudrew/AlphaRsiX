<template>
  <div class="macro-wind-bar">
    <div class="mw-left">
      <span class="mw-badge" :class="alpharsixToneClass">
        <span class="mw-dot" />
        宏观风向 · {{ ctx?.alpharsixLabel || '加载中...' }}
      </span>
      <el-tag v-if="ctx?.stale || store.macroRefreshFailed" type="warning" size="small" style="height: 20px; font-size: 10.5px">
        {{ store.macroRefreshFailed ? (ctx ? '刷新失败 · 保留上次数据' : '宏观数据未取得') : '缓存降级' }}
      </el-tag>
    </div>

    <div class="mw-factors mono">
      <div v-for="f in displayFactors" :key="f.code" class="mw-item" :title="f.error || `${f.name} (${f.yahooSymbol})`">
        <span class="mw-name">{{ f.name }}</span>
        <span class="mw-price">{{ f.ok ? formatVal(f) : '--' }}</span>
        <span v-if="f.ok" class="mw-pct" :class="f.changePct >= 0 ? 'up' : 'down'">
          {{ f.changePct >= 0 ? '+' : '' }}{{ Number(f.changePct).toFixed(2) }}%
        </span>
      </div>
    </div>

    <div class="mw-right">
      <span v-if="ctx?.updatedAtUtcMs" class="mw-hint">快照 {{ formatUtc(ctx.updatedAtUtcMs) }} UTC</span>
      <el-tooltip v-if="ctx?.summary" :content="ctx.summary" placement="bottom-end">
        <span class="mw-hint">联动解读 ⓘ</span>
      </el-tooltip>
      <el-button link size="small" :loading="loading" class="mw-refresh" @click="load(true)">
        刷新
      </el-button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { formatUtc } from '@/api/client';
import { usePolling } from '@/composables/usePolling';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import type { MacroFactorItem } from '@/types/alpharsix';

const store = useAlpharsixStore();
const ctx = computed(() => store.macroContext);
const loading = computed(() => store.macroLoading);

const displayFactors = computed(() => {
  const list: MacroFactorItem[] = ctx.value?.factors || [];
  return list.filter((f) => f.code !== 'GOLD_REF');
});

const alpharsixToneClass = computed(() => {
  const code = ctx.value?.alpharsixCode || '';
  if (code === 'SAFE_HAVEN_BULL' || code === 'GOLD_BULLISH_DIVERGENCE' || code === 'USD_WEAK_TAILWIND') return 'bull';
  if (code === 'USD_YIELD_PRESSURE') return 'bear';
  if (code === 'RISK_ON') return 'warn';
  return 'neutral';
});

function formatVal(f: MacroFactorItem) {
  const d = typeof f.decimals === 'number' ? f.decimals : 2;
  const suffix = f.unit === '%' ? '%' : '';
  return `${Number(f.price).toFixed(d)}${suffix}`;
}

async function load(force = false) {
  await store.refreshMacroContext(force);
}

usePolling(() => {
  if (document.visibilityState !== 'hidden') return load(false);
}, 60_000);
</script>

<style scoped>
.macro-wind-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
  padding: 9px 14px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  box-shadow: var(--shadow-card);
}
.mw-left {
  display: flex;
  align-items: center;
  gap: 8px;
}
.mw-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 600;
  padding: 3px 10px;
  border-radius: 999px;
}
.mw-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}
.mw-badge.bull { background: var(--tint-green); color: var(--apple-green); border: 1px solid var(--tint-green-border); }
.mw-badge.bear { background: var(--tint-red); color: var(--apple-red); border: 1px solid var(--tint-red-border); }
.mw-badge.warn { background: var(--tint-orange); color: var(--apple-orange); border: 1px solid var(--tint-orange-border); }
.mw-badge.neutral { background: var(--tint-blue); color: var(--apple-blue); border: 1px solid var(--tint-blue-border); }
.mw-factors {
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 12px;
}
.mw-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.mw-name { color: var(--text-tertiary); font-size: 11px; font-weight: 500; }
.mw-price { color: var(--text-primary); font-weight: 600; }
.mw-pct { font-size: 11px; font-weight: 600; }
.mw-pct.up { color: var(--apple-green); }
.mw-pct.down { color: var(--apple-red); }
.mw-right {
  display: flex;
  align-items: center;
  gap: 10px;
}
.mw-hint {
  font-size: 11.5px;
  color: var(--apple-blue);
  cursor: help;
  font-weight: 500;
}
.mw-refresh {
  color: var(--text-secondary) !important;
  font-size: 11.5px;
}
</style>
