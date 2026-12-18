<template>
  <span class="market-feed" :class="{ degraded }" role="status">
    {{ quote?.sourceName || quote?.sourceId || '来源未核实' }} · {{ label }}
    <template v-if="quote?.fallback"> · 备用源</template>
    <template v-if="quote?.lastBarUtcMs"> · 源 M1 {{ formatUtc(quote.lastBarUtcMs) }} UTC（{{ age }} 秒前）</template>
    <template v-if="quote?.spreadSource === 'MT5_QUOTE'"> · MT5 上报点差 {{ spreadText }}</template>
    <template v-else-if="quote?.spreadSource === 'CONFIG_DEFAULT'"> · 配置默认点差 {{ spreadText }}</template>
    <template v-if="quote?.warmupStatus === 'MISSING' || quote?.warmupStatus === 'PARTIAL'"> · 高周期预热数据不足</template>
    <template v-if="candleUtcMs"> · 当前周期末棒 {{ formatUtc(candleUtcMs) }} UTC</template>
  </span>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { formatUtc } from '@/api/client';
import type { MarketFeedQuote } from '@/utils/marketFeed';

const props = defineProps<{ quote?: MarketFeedQuote; threshold?: number; nowMs: number; candleUtcMs?: number }>();
const age = computed(() => Math.max(0, Math.floor((props.nowMs - (props.quote?.lastBarUtcMs ?? props.nowMs)) / 1000)));
const status = computed(() => {
  const q = props.quote;
  if (q?.status !== 'LIVE') return q?.status || 'UNKNOWN';
  if (!q.lastBarUtcMs || q.lastBarUtcMs > props.nowMs) return 'UNKNOWN';
  return props.threshold && props.nowMs - q.lastBarUtcMs > props.threshold * 1000 ? 'STALE' : 'LIVE';
});
const label = computed(() => ({
  LIVE: '在线批次', MARKET_CLOSED: '发布时休市', OFFLINE: '离线 CSV',
  STALE: '数据已过时', INVALID_TIMESTAMP: '时间戳异常', UNAVAILABLE: '本轮无数据', UNKNOWN: '未核实时效',
})[status.value] || '未核实时效');
const spreadText = computed(() => props.quote?.spreadPrice?.toFixed(6).replace(/0+$/, '').replace(/\.$/, '') ?? '—');
const degraded = computed(() => status.value !== 'LIVE');
</script>

<style scoped>
.market-feed { font-size: 11px; color: var(--text-secondary); }
.degraded { color: var(--el-color-warning); }
</style>
