<template>
  <div class="cross-panel" v-if="analytics && analytics.symbolCount > 0">
    <!-- 1. HIGH-CLARITY OPPORTUNITY RADAR TOP-N -->
    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <span class="card-hdr-title">🎯 全市场高清晰度机会雷达（策略无关结构评分 Top-{{ shownOpps.length }}）</span>
            <el-tag size="small" effect="plain" type="info">共振 + 形态 + 关键位空间 + 订单流</el-tag>
          </div>
          <span v-if="analytics.strongestPairHint" class="hint-pill mono">{{ analytics.strongestPairHint }}</span>
        </div>
      </template>

      <div class="opp-grid">
        <div
          v-for="(item, idx) in shownOpps"
          :key="item.symbol"
          class="opp-card"
          :class="{ halt: item.executionHaltActive }"
          @click="openChart(item.symbol, item.recommendedTf)"
        >
          <div class="opp-top">
            <div class="opp-sym-wrap">
              <span class="opp-rank">#{{ idx + 1 }}</span>
              <b class="opp-sym mono">{{ item.symbol }}</b>
              <el-tag
                size="small"
                effect="dark"
                :type="item.executionHaltActive ? 'danger' : (item.bias === 'BULLISH' ? 'success' : (item.bias === 'BEARISH' ? 'danger' : 'info'))"
              >
                {{ item.executionHaltActive ? ALPHARSIX_CN.HALT : `${DIR_ICON[item.bias] || '—'} ${DIR_CN[item.bias] || '中性'}` }}
              </el-tag>
            </div>
            <div class="opp-score mono" :style="{ color: scoreColor(item.clarityScore, item.executionHaltActive) }">
              {{ item.clarityScore }}<span class="opp-score-max">/100</span>
            </div>
          </div>

          <div class="opp-setup">
            <span>{{ item.setupType }}</span>
            <span class="mono opp-meta">推荐 {{ tfLabel(item.recommendedTf) }} · 共振 {{ item.overallAlignmentScore > 0 ? '+' : '' }}{{ item.overallAlignmentScore }}</span>
          </div>

          <div class="opp-levels mono" v-if="item.nearestSupport || item.nearestResistance">
            <span>S: {{ item.nearestSupport ?? '--' }}</span>
            <span>现价: <b>{{ item.referencePrice }}</b></span>
            <span>R: {{ item.nearestResistance ?? '--' }}</span>
            <span v-if="item.roomToTargetAtr != null" style="color: var(--apple-blue)">空间 {{ item.roomToTargetAtr }} ATR</span>
          </div>

          <div v-if="item.forecastSynthesis" class="opp-reasons">
            <span v-if="item.forecastSynthesis.status === 'READY'" class="reason-chip">
              启发式研判 · 评分 {{ Math.round(item.forecastSynthesis.score) }}
              · 置信度 {{ Math.round(item.forecastSynthesis.confidence * 100) }}%
              <template v-if="item.forecastSynthesis.calendarRiskLevel === 'HIGH'"> · 高风险事件</template>
            </span>
            <span v-else class="reason-chip">
              {{ item.forecastSynthesis.status === 'HALT' ? 'HALT 未解除' : '暂无可用研判' }}
            </span>
          </div>

          <div class="opp-reasons">
            <span v-for="r in (item.reasons || [])" :key="r" class="reason-chip">{{ r }}</span>
          </div>
        </div>
      </div>
    </el-card>

    <!-- 2. CURRENCY STRENGTH + CORRELATION MATRIX -->
    <div class="cross-grid-2" :class="{ single: compact }">
      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">💱 货币相对强弱指数（Currency Strength）</span>
            <el-radio-group v-model="strengthTf" size="small">
              <el-radio-button value="M15">M15</el-radio-button>
              <el-radio-button value="H1">H1</el-radio-button>
              <el-radio-button value="H4">H4</el-radio-button>
            </el-radio-group>
          </div>
        </template>

        <div class="ccy-list">
          <div v-for="c in strengthRows" :key="c.currency" class="ccy-row">
            <div class="ccy-name mono">
              <b>{{ c.currency }}</b>
              <span class="ccy-cnt">({{ c.pairCount }})</span>
            </div>
            <div class="ccy-bar-track">
              <div class="ccy-zero" />
              <div
                class="ccy-bar-fill"
                :class="c.score >= 0 ? 'pos' : 'neg'"
                :style="barStyle(c.score)"
              />
            </div>
            <div class="ccy-val mono" :style="{ color: c.score >= 25 ? 'var(--apple-green)' : (c.score <= -25 ? 'var(--apple-red)' : 'var(--text-secondary)') }">
              {{ c.score > 0 ? '+' : '' }}{{ c.score.toFixed(0) }}
            </div>
          </div>
        </div>
      </el-card>

      <el-card v-if="!compact && corrSymbols.length >= 2" shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">🔗 跨品种滚动相关性矩阵 ({{ analytics.correlationMatrix?.timeframe || 'H1' }})</span>
            <el-tag
              v-if="highCorrPairs.length > 0"
              type="warning"
              size="small"
              effect="dark"
            >
              {{ highCorrPairs.length }} 组强相关 (|r|≥0.70)
            </el-tag>
            <el-tag v-else type="success" size="small" effect="plain">风险分散良好</el-tag>
          </div>
        </template>

        <div class="corr-scroll">
          <table class="corr-tbl mono">
            <thead>
              <tr>
                <th />
                <th v-for="s in corrSymbols" :key="s">{{ s }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, i) in corrMatrix" :key="corrSymbols[i]">
                <td class="corr-sym">{{ corrSymbols[i] }}</td>
                <td
                  v-for="(val, j) in row"
                  :key="j"
                  class="corr-cell"
                  :style="corrCellStyle(val, i === j)"
                >
                  {{ val.toFixed(2) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="highCorrPairs.length > 0" class="corr-warns">
          <div v-for="w in highCorrPairs.slice(0, 4)" :key="`${w.symbolA}_${w.symbolB}`" class="cw-item">
            <el-tag size="small" :type="w.relation === 'POSITIVE_CROWDED' ? 'warning' : 'info'" effect="plain">
              {{ w.relation === 'POSITIVE_CROWDED' ? '同向拥挤' : '反向对冲' }}
            </el-tag>
            <span class="mono"><b>{{ w.symbolA }}</b> ↔ <b>{{ w.symbolB }}</b>: r = {{ w.correlation >= 0 ? '+' : '' }}{{ w.correlation.toFixed(2) }} (n={{ w.overlappingBars }})</span>
          </div>
        </div>
      </el-card>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed } from 'vue';
import { useRouter } from 'vue-router';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { tfLabel, ALPHARSIX_CN, DIR_CN, DIR_ICON } from '@/api/client';
import type { CrossSymbolOpportunity, CurrencyStrengthRow, HighCorrelationPair } from '@/types/alpharsix';

const props = withDefaults(defineProps<{
  compact?: boolean;
  maxOpportunities?: number;
}>(), {
  compact: false,
  maxOpportunities: 6
});

const router = useRouter();
const store = useAlpharsixStore();
const strengthTf = ref<'M15' | 'H1' | 'H4'>('H1');

const analytics = computed(() => store.crossAnalytics);
const shownOpps = computed<CrossSymbolOpportunity[]>(() => {
  const list = analytics.value?.opportunities || [];
  return list.slice(0, props.maxOpportunities).map((item) => {
    const forecast = item.forecastSynthesis;
    if (!forecast) return item;
    return {
      ...item,
      bias: forecast.bias,
      executionHaltActive: item.executionHaltActive || forecast.status === 'HALT',
      referencePrice: forecast.sourceMidprice ?? '--',
      nearestSupport: forecast.keySupport,
      nearestResistance: forecast.keyResistance,
      roomToTargetAtr: forecast.keyLevelRoomAtr
    };
  });
});
const strengthRows = computed<CurrencyStrengthRow[]>(() => {
  const map = analytics.value?.currencyStrengthByTf || {};
  return map[strengthTf.value] || map['H1'] || [];
});
const corrSymbols = computed<string[]>(() => analytics.value?.correlationMatrix?.symbols || []);
const corrMatrix = computed<number[][]>(() => analytics.value?.correlationMatrix?.matrix || []);
const highCorrPairs = computed<HighCorrelationPair[]>(() => analytics.value?.correlationMatrix?.highCorrelationPairs || []);

function scoreColor(score: number, halt: boolean) {
  if (halt) return 'var(--apple-red)';
  if (score >= 70) return 'var(--apple-green)';
  if (score >= 45) return 'var(--apple-blue)';
  return 'var(--text-secondary)';
}

function barStyle(score: number) {
  const pct = Math.min(50, Math.abs(score) / 2);
  if (score >= 0) {
    return { left: '50%', width: `${pct}%` };
  }
  return { left: `${50 - pct}%`, width: `${pct}%` };
}

function corrCellStyle(val: number, diag: boolean) {
  if (diag) return { background: 'var(--bg-muted)', color: 'var(--text-tertiary)' };
  const abs = Math.min(1, Math.abs(val));
  if (val > 0.15) {
    return { background: `rgba(52, 199, 89, ${(abs * 0.38).toFixed(2)})`, fontWeight: abs >= 0.7 ? '700' : '500' };
  }
  if (val < -0.15) {
    return { background: `rgba(255, 59, 48, ${(abs * 0.38).toFixed(2)})`, fontWeight: abs >= 0.7 ? '700' : '500' };
  }
  return {};
}

function openChart(sym: string, tf: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = tf || 'H1';
  router.push('/chart');
}
</script>

<style scoped>
.cross-panel { display: flex; flex-direction: column; gap: 14px; }
.card-hdr { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; }
.card-hdr-title { font-weight: 600; font-size: 14px; color: var(--text-primary); }
.hint-pill { font-size: 11.5px; color: var(--apple-blue); background: var(--bg-muted); padding: 3px 9px; border-radius: 999px; }

.opp-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(290px, 1fr)); gap: 10px; }
.opp-card {
  border: 1px solid var(--border-hairline);
  background: var(--bg-surface);
  border-radius: 10px;
  padding: 11px 13px;
  cursor: pointer;
  transition: border-color 0.15s, transform 0.15s;
}
.opp-card:hover { border-color: var(--apple-blue); transform: translateY(-1px); }
.opp-card.halt { border-color: rgba(255, 59, 48, 0.5); }
.opp-top { display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px; }
.opp-sym-wrap { display: flex; align-items: center; gap: 6px; }
.opp-rank { font-size: 11px; color: var(--text-tertiary); font-weight: 700; }
.opp-sym { font-size: 14px; }
.opp-score { font-size: 18px; font-weight: 700; }
.opp-score-max { font-size: 11px; font-weight: 400; color: var(--text-tertiary); }
.opp-setup { display: flex; justify-content: space-between; align-items: center; font-size: 12px; color: var(--text-primary); margin-bottom: 6px; }
.opp-meta { font-size: 11px; color: var(--text-secondary); }
.opp-levels { display: flex; flex-wrap: wrap; gap: 8px; font-size: 11px; color: var(--text-secondary); margin-bottom: 7px; padding-top: 5px; border-top: 1px dashed var(--border-hairline); }
.opp-reasons { display: flex; flex-wrap: wrap; gap: 4px; }
.reason-chip { font-size: 11px; padding: 2px 6px; border-radius: 5px; background: var(--bg-muted); color: var(--text-secondary); }

.cross-grid-2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(420px, 1fr)); gap: 14px; }
.cross-grid-2.single { grid-template-columns: 1fr; }

.ccy-list { display: flex; flex-direction: column; gap: 8px; }
.ccy-row { display: grid; grid-template-columns: 74px 1fr 48px; align-items: center; gap: 10px; }
.ccy-name { font-size: 12.5px; }
.ccy-cnt { font-size: 10.5px; color: var(--text-tertiary); margin-left: 2px; }
.ccy-bar-track { position: relative; height: 14px; background: var(--bg-muted); border-radius: 7px; overflow: hidden; }
.ccy-zero { position: absolute; left: 50%; top: 0; bottom: 0; width: 1px; background: var(--border-hairline); }
.ccy-bar-fill { position: absolute; top: 2px; bottom: 2px; border-radius: 4px; transition: width 0.2s, left 0.2s; }
.ccy-bar-fill.pos { background: var(--apple-green); }
.ccy-bar-fill.neg { background: var(--apple-red); }
.ccy-val { text-align: right; font-size: 12px; font-weight: 600; }

.corr-scroll { overflow-x: auto; }
.corr-tbl { width: 100%; border-collapse: collapse; font-size: 11.5px; text-align: center; }
.corr-tbl th, .corr-tbl td { border: 1px solid var(--border-hairline); padding: 5px 6px; }
.corr-tbl th, .corr-sym { font-weight: 600; background: var(--bg-muted); color: var(--text-secondary); }
.corr-cell { color: var(--text-primary); }
.corr-warns { margin-top: 10px; display: flex; flex-direction: column; gap: 5px; }
.cw-item { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--text-secondary); }
</style>
