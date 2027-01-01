<template>
  <div class="page-section">
    <AdminPageHeader
      :title="activeTab === 'config' ? '指标参数 (YAML)' : '指标雷达'"
      :subtitle="activeTab === 'config' ? '外置管理 EMA / MACD / BOLL / RSI / KDJ / VPVR / 关键位 / 订单流流式计算参数' : '全品种 × 8 周期多维度流式技术指标共振与超买超卖扫描'"
      :icon="activeTab === 'config' ? 'SetUp' : 'DataLine'"
    >
      <template #actions>
        <el-button
          v-if="activeTab === 'radar'"
          size="small"
          plain
          @click="setTab('config')"
        >
          指标参数配置 →
        </el-button>
        <template v-else>
          <el-button size="small" plain @click="setTab('radar')">返回指标雷达</el-button>
          <el-button size="small" type="primary" :loading="savingCfg" @click="saveConfig">保存指标参数</el-button>
        </template>
      </template>
    </AdminPageHeader>

    <template v-if="activeTab === 'radar'">
    <div class="kpi-grid">
      <div class="kpi-box">
        <div class="kpi-label">生效监控信号总数</div>
        <div class="kpi-val" style="color: var(--apple-blue)">{{ store.activeLiveAlerts.length }}</div>
        <div class="kpi-sub">高优先级 {{ highCount }} 条 · <el-button link type="primary" size="small" style="padding: 0; height: auto" @click="router.push({ path: '/alerts', query: { tab: 'symbols' } })">配置提醒品种 →</el-button></div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">超买 / 超卖警戒单元格</div>
        <div class="kpi-val" style="color: var(--apple-orange)">{{ extremeRsiCount }}</div>
        <div class="kpi-sub">全品种 × 8 周期 RSI(14) ≥ 70 或 ≤ 30</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">EMA 多头 / 空头排列</div>
        <div class="kpi-val">
          <span style="color: var(--apple-green)">{{ bullAlignedCount }}</span>
          <span style="font-size: 13px; color: var(--text-tertiary)"> / </span>
          <span style="color: var(--apple-red)">{{ bearAlignedCount }}</span>
        </div>
        <div class="kpi-sub">EMA 9 / 21 / 55 趋势共振扫描</div>
      </div>
      <div class="kpi-box">
        <div class="kpi-label">布林带收口 (Squeeze)</div>
        <div class="kpi-val" style="color: var(--apple-purple)">{{ squeezeCount }}</div>
        <div class="kpi-sub">低波蓄势 · 变盘突破前兆</div>
      </div>
    </div>

    <el-card shadow="never">
          <div class="radar-toolbar">
            <span class="hint-text">点击任意单元格直接跳转 K 线复盘终端查看对应周期的 EMA / BOLL / VPVR / MACD / RSI / KDJ</span>
            <el-select v-model="radarMetric" size="small" style="width: 195px">
              <el-option label="综合摘要 (EMA + RSI + MACD)" value="ALL" />
              <el-option label="超买超卖 (RSI + KDJ)" value="OSC" />
              <el-option label="趋势均线 (EMA 排列 + MACD)" value="TREND" />
              <el-option label="量价筹码 (POC 偏离 + 量比 + BOLL)" value="VOL" />
            </el-select>
          </div>

          <el-empty v-if="!radarSymbols.length" description="暂无指标雷达数据，请点击顶栏「立即同步实时行情」" />
          <div v-else class="radar-scroll">
            <table class="radar-tbl">
              <thead>
                <tr>
                  <th>品种</th>
                  <th v-for="tf in TFS" :key="tf">{{ tfLabel(tf) }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="sym in radarSymbols" :key="sym">
                  <td class="sym-cell"><b>{{ sym }}</b></td>
                  <td v-for="tf in TFS" :key="tf" class="ind-td">
                    <div
                      v-if="cellOf(sym, tf)"
                      class="ind-cell"
                      :class="cellTone(cellOf(sym, tf))"
                      @click="openChart(sym, tf)"
                    >
                      <template v-if="radarMetric === 'ALL'">
                        <div class="ic-top">
                          <span :class="alignCls(cellOf(sym, tf).emaAlignment)">
                            {{ alignText(cellOf(sym, tf).emaAlignment) }}
                          </span>
                          <span class="mono" :style="{ color: rsiColor(cellOf(sym, tf).rsi14) }">
                            R:{{ cellOf(sym, tf).rsi14.toFixed(0) }}
                          </span>
                        </div>
                        <div class="ic-sub mono">
                          <span :style="{ color: cellOf(sym, tf).macdHist >= 0 ? 'var(--apple-green)' : 'var(--apple-red)' }">
                            M:{{ cellOf(sym, tf).macdHist >= 0 ? '+' : '' }}{{ cellOf(sym, tf).macdHist.toFixed(3) }}
                          </span>
                          <span v-if="cellOf(sym, tf).bollSqueeze" class="sqz-tag">SQZ</span>
                        </div>
                      </template>

                      <template v-else-if="radarMetric === 'OSC'">
                        <div class="ic-top mono" :style="{ color: rsiColor(cellOf(sym, tf).rsi14) }">
                          RSI {{ cellOf(sym, tf).rsi14.toFixed(1) }}
                        </div>
                        <div class="ic-sub mono">
                          J: {{ cellOf(sym, tf).kdjJ.toFixed(1) }} · {{ rsiTag(cellOf(sym, tf).rsi14) }}
                        </div>
                      </template>

                      <template v-else-if="radarMetric === 'TREND'">
                        <div class="ic-top" :class="alignCls(cellOf(sym, tf).emaAlignment)">
                          {{ alignText(cellOf(sym, tf).emaAlignment) }}
                        </div>
                        <div class="ic-sub mono" :style="{ color: cellOf(sym, tf).macdLine >= cellOf(sym, tf).macdSignal ? 'var(--apple-green)' : 'var(--apple-red)' }">
                          {{ cellOf(sym, tf).macdLine >= cellOf(sym, tf).macdSignal ? 'MACD 多' : 'MACD 空' }}
                        </div>
                      </template>

                      <template v-else>
                        <div class="ic-top mono">
                          POC {{ pocDiffText(cellOf(sym, tf)) }}
                        </div>
                        <div class="ic-sub mono">
                          量比 {{ cellOf(sym, tf).volumeRatio.toFixed(1) }}x · BW {{ cellOf(sym, tf).bollWidthPct.toFixed(2) }}%
                        </div>
                      </template>
                    </div>
                    <div v-else class="ind-empty mono">--</div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
    </el-card>
    </template>

    <!-- LEVEL-3 VIEW B: INDICATOR PARAMETERS CONFIG (SETTINGS DOMAIN) -->
    <el-card v-else shadow="never">
          <div v-if="cfg" class="cfg-wrap">
            <div class="cfg-actions">
              <el-switch v-model="cfg.enabled" active-text="启用技术指标计算引擎" />
              <div style="margin-left: auto; display: flex; gap: 8px">
                <el-button size="small" plain @click="router.push({ path: '/alerts', query: { tab: 'rules' } })">前往提醒规则配置 →</el-button>
                <el-button size="small" type="primary" :loading="savingCfg" @click="saveConfig">保存指标参数</el-button>
              </div>
            </div>

            <div class="cfg-grid">
              <el-card shadow="never" class="sub-card">
                <template #header><span>EMA / MACD / BOLL 参数</span></template>
                <el-form label-position="top" size="small" class="form-3">
                  <el-form-item label="EMA 快线"><el-input-number v-model="cfg.ema.fastPeriod" :min="2" style="width: 100%" /></el-form-item>
                  <el-form-item label="EMA 中线"><el-input-number v-model="cfg.ema.midPeriod" :min="3" style="width: 100%" /></el-form-item>
                  <el-form-item label="EMA 慢线"><el-input-number v-model="cfg.ema.slowPeriod" :min="5" style="width: 100%" /></el-form-item>
                  <el-form-item label="EMA 趋势线"><el-input-number v-model="cfg.ema.trendPeriod" :min="20" style="width: 100%" /></el-form-item>
                  <el-form-item label="MACD Fast"><el-input-number v-model="cfg.macd.fastPeriod" :min="2" style="width: 100%" /></el-form-item>
                  <el-form-item label="MACD Slow"><el-input-number v-model="cfg.macd.slowPeriod" :min="5" style="width: 100%" /></el-form-item>
                  <el-form-item label="MACD Signal"><el-input-number v-model="cfg.macd.signalPeriod" :min="2" style="width: 100%" /></el-form-item>
                  <el-form-item label="BOLL 周期"><el-input-number v-model="cfg.boll.period" :min="5" style="width: 100%" /></el-form-item>
                  <el-form-item label="BOLL 倍数 σ"><el-input-number v-model="cfg.boll.stdDevMultiplier" :step="0.1" :precision="1" style="width: 100%" /></el-form-item>
                </el-form>
              </el-card>

              <el-card shadow="never" class="sub-card">
                <template #header><span>RSI / KDJ / VPVR 成交量分布参数</span></template>
                <el-form label-position="top" size="small" class="form-3">
                  <el-form-item label="RSI 周期"><el-input-number v-model="cfg.rsi.period" :min="2" style="width: 100%" /></el-form-item>
                  <el-form-item label="RSI 超买线"><el-input-number v-model="cfg.rsi.overbought" :step="1" style="width: 100%" /></el-form-item>
                  <el-form-item label="RSI 超卖线"><el-input-number v-model="cfg.rsi.oversold" :step="1" style="width: 100%" /></el-form-item>
                  <el-form-item label="KDJ 周期"><el-input-number v-model="cfg.kdj.period" :min="2" style="width: 100%" /></el-form-item>
                  <el-form-item label="KDJ 超买"><el-input-number v-model="cfg.kdj.overbought" :step="1" style="width: 100%" /></el-form-item>
                  <el-form-item label="KDJ 超卖"><el-input-number v-model="cfg.kdj.oversold" :step="1" style="width: 100%" /></el-form-item>
                  <el-form-item label="VPVR 回看K线数"><el-input-number v-model="cfg.volumeProfile.lookbackBars" :step="10" style="width: 100%" /></el-form-item>
                  <el-form-item label="VPVR 价位分箱数"><el-input-number v-model="cfg.volumeProfile.binCount" :min="10" :max="60" style="width: 100%" /></el-form-item>
                  <el-form-item label="放量异动倍率"><el-input-number v-model="cfg.volumeProfile.volumeSpikeRatio" :step="0.2" :precision="1" style="width: 100%" /></el-form-item>
                </el-form>
              </el-card>

              <el-card v-if="cfg.keyLevels" shadow="never" class="sub-card">
                <template #header>
                  <div style="display: flex; justify-content: space-between; align-items: center">
                    <span>智能关键点位矩阵 &amp; 扫损区参数</span>
                    <el-switch v-model="cfg.keyLevels.enabled" size="small" active-text="启用" />
                  </div>
                </template>
                <el-form label-position="top" size="small" class="form-3">
                  <el-form-item label="共振聚类带宽 (×ATR)">
                    <el-input-number v-model="cfg.keyLevels.clusterAtrFraction" :min="0.05" :max="1.0" :step="0.02" :precision="2" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="等高/等低扫损容差 (×ATR)">
                    <el-input-number v-model="cfg.keyLevels.sweepToleranceAtrFraction" :min="0.04" :max="0.6" :step="0.02" :precision="2" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="波段回看K线数">
                    <el-input-number v-model="cfg.keyLevels.swingLookbackBars" :min="12" :max="200" :step="4" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="最大展示距离 (×ATR)">
                    <el-input-number v-model="cfg.keyLevels.maxDisplayDistanceAtr" :min="1.5" :max="20.0" :step="0.5" :precision="1" style="width: 100%" />
                  </el-form-item>
                </el-form>
              </el-card>

              <el-card v-if="cfg.orderFlow" shadow="never" class="sub-card">
                <template #header>
                  <div style="display: flex; justify-content: space-between; align-items: center">
                    <span>双模订单流 CVD &amp; 资金炸弹参数</span>
                    <el-switch v-model="cfg.orderFlow.enabled" size="small" active-text="启用" />
                  </div>
                </template>
                <el-form label-position="top" size="small" class="form-3">
                  <el-form-item label="有量炸弹量比阈值">
                    <el-input-number v-model="cfg.orderFlow.bombVolumeRatio" :min="1.3" :step="0.2" :precision="1" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="波幅/中位ATR阈值">
                    <el-input-number v-model="cfg.orderFlow.bombRangeAtrRatio" :min="1.1" :step="0.1" :precision="2" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="突破实体最小占比">
                    <el-input-number v-model="cfg.orderFlow.bombMinBodyRatio" :min="0.15" :max="0.95" :step="0.05" :precision="2" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="扫损吸收影线占比">
                    <el-input-number v-model="cfg.orderFlow.absorptionWickRatio" :min="0.35" :max="0.90" :step="0.05" :precision="2" style="width: 100%" />
                  </el-form-item>
                  <el-form-item label="内存提醒保留上限">
                    <el-input-number v-model="cfg.orderFlow.maxStoredAlerts" :min="100" :step="200" style="width: 100%" />
                  </el-form-item>
                </el-form>
              </el-card>
            </div>
          </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { getErrorMessage, reportClientIssue } from '@/utils/diagnostics';
import { ref, computed, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, TFS, tfLabel } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import type { IndicatorRadarCell } from '@/types/alpharsix';
import AdminPageHeader from '@/components/AdminPageHeader.vue';

interface IndicatorEngineConfig {
  enabled: boolean;
  ema: { fastPeriod: number; midPeriod: number; slowPeriod: number; trendPeriod: number };
  macd: { fastPeriod: number; slowPeriod: number; signalPeriod: number };
  boll: { period: number; stdDevMultiplier: number };
  rsi: { period: number; overbought: number; oversold: number };
  kdj: { period: number; overbought: number; oversold: number };
  volumeProfile: { lookbackBars: number; binCount: number; volumeSpikeRatio: number };
  keyLevels?: {
    enabled: boolean;
    clusterAtrFraction: number;
    sweepToleranceAtrFraction: number;
    swingLookbackBars: number;
    maxDisplayDistanceAtr: number;
  };
  orderFlow?: {
    enabled: boolean;
    bombVolumeRatio: number;
    bombRangeAtrRatio: number;
    bombMinBodyRatio: number;
    absorptionWickRatio: number;
    maxStoredAlerts: number;
  };
  alerts?: Record<string, unknown>;
  [key: string]: unknown;
}

const router = useRouter();
const store = useAlpharsixStore();

const { activeTab, setTab } = useUrlTab(['radar', 'config'] as const, 'radar');
const radarMetric = ref<'ALL' | 'OSC' | 'TREND' | 'VOL'>('ALL');

const cfg = ref<IndicatorEngineConfig | null>(null);
const savingCfg = ref(false);

const radarMap = computed<Record<string, Record<string, IndicatorRadarCell>>>(() => store.indicatorRadar?.symbols || {});
const radarSymbols = computed(() => Object.keys(radarMap.value));

const allRadarCells = computed(() => {
  const list: IndicatorRadarCell[] = [];
  for (const sym of radarSymbols.value) {
    for (const tf of TFS) {
      const c = radarMap.value[sym]?.[tf];
      if (c) list.push(c);
    }
  }
  return list;
});

const highCount = computed(() => store.activeLiveAlerts.filter((a) => a.severity === 'HIGH').length);
const extremeRsiCount = computed(() => allRadarCells.value.filter((c) => c.rsi14 >= 70 || c.rsi14 <= 30).length);
const bullAlignedCount = computed(() => allRadarCells.value.filter((c) => c.emaAlignment === 'BULL_ALIGNED').length);
const bearAlignedCount = computed(() => allRadarCells.value.filter((c) => c.emaAlignment === 'BEAR_ALIGNED').length);
const squeezeCount = computed(() => allRadarCells.value.filter((c) => c.bollSqueeze).length);

function cellOf(sym: string, tf: string) {
  return radarMap.value[sym]?.[tf];
}

function rsiColor(v: number) {
  if (v >= 70) return 'var(--apple-red)';
  if (v <= 30) return 'var(--apple-green)';
  return 'var(--apple-blue)';
}

function rsiTag(v: number) {
  if (v >= 70) return '超买';
  if (v <= 30) return '超卖';
  return '中性';
}

function alignText(a: string) {
  if (a === 'BULL_ALIGNED') return '▲ 多头';
  if (a === 'BEAR_ALIGNED') return '▼ 空头';
  return '— 交织';
}

function alignCls(a: string) {
  if (a === 'BULL_ALIGNED') return 'c-up';
  if (a === 'BEAR_ALIGNED') return 'c-down';
  return 'c-flat';
}

function cellTone(c: IndicatorRadarCell) {
  if (c.rsi14 >= 70) return 'tone-ob';
  if (c.rsi14 <= 30) return 'tone-os';
  if (c.emaAlignment === 'BULL_ALIGNED' && c.macdHist > 0) return 'tone-bull';
  if (c.emaAlignment === 'BEAR_ALIGNED' && c.macdHist < 0) return 'tone-bear';
  return '';
}

function pocDiffText(c: IndicatorRadarCell) {
  if (!c.pocPrice || !c.close) return '--';
  const pct = ((c.close - c.pocPrice) / c.pocPrice) * 100;
  return `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`;
}

function openChart(sym: string, tf: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = tf;
  router.push('/chart');
}

async function loadConfig() {
  try {
    const res = await apiRequest<{ config?: IndicatorEngineConfig }>('/indicators/config');
    const c = (res.config || {}) as IndicatorEngineConfig;
    if (!c.keyLevels) {
      c.keyLevels = { enabled: true, clusterAtrFraction: 0.22, sweepToleranceAtrFraction: 0.16, swingLookbackBars: 48, maxDisplayDistanceAtr: 6.0 };
    }
    if (!c.orderFlow) {
      c.orderFlow = { enabled: true, bombVolumeRatio: 2.6, bombRangeAtrRatio: 1.65, bombMinBodyRatio: 0.45, absorptionWickRatio: 0.55, maxStoredAlerts: 2000 };
    }
    cfg.value = c;
  } catch (err: unknown) {
    reportClientIssue('IndicatorsView:loadConfig', err);
  }
}

async function saveConfig() {
  if (!cfg.value) return;
  savingCfg.value = true;
  try {
    // Keep the latest alert rules managed by AlertsView intact
    const latest = await apiRequest<{ config?: { alerts?: Record<string, unknown> } }>('/indicators/config').catch(() => null);
    const merged = {
      ...cfg.value,
      alerts: latest?.config?.alerts || cfg.value.alerts
    };
    await apiRequest('/indicators/config', 'PUT', { config: merged });
    await store.refreshAlertConfig();
    ElMessage.success('技术指标计算参数已保存到 config/indicators-default.yaml，下次实时同步立即生效');
  } catch (e: unknown) {
    ElMessage.error(`保存失败: ${getErrorMessage(e)}`);
  } finally {
    savingCfg.value = false;
  }
}

onMounted(() => {
  loadConfig();
});
</script>

<style scoped>
.radar-toolbar, .filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}
.hint-text { font-size: 12px; color: var(--text-tertiary); }
.radar-scroll { overflow-x: auto; }
.radar-tbl { width: 100%; border-collapse: separate; border-spacing: 6px; }
.radar-tbl th {
  background: var(--bg-subtle);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 600;
  padding: 8px 6px;
  border-radius: 9px;
}
.sym-cell {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 8px 12px;
  min-width: 96px;
  color: var(--text-primary);
}
.ind-td { padding: 0; }
.ind-cell {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 8px 9px;
  min-width: 114px;
  cursor: pointer;
  transition: transform 0.14s ease, border-color 0.14s ease, box-shadow 0.14s ease;
}
.ind-cell:hover { transform: translateY(-1px); border-color: var(--apple-blue); box-shadow: 0 0 0 1px var(--tint-blue-border); }
.ind-cell.tone-bull { background: var(--tint-green); border-color: var(--tint-green-border); }
.ind-cell.tone-bear { background: var(--tint-red); border-color: var(--tint-red-border); }
.ind-cell.tone-ob { background: var(--tint-red); border-color: var(--apple-red); }
.ind-cell.tone-os { background: var(--tint-green); border-color: var(--apple-green); }
.ind-empty { text-align: center; padding: 10px; color: var(--text-tertiary); background: var(--bg-subtle); border-radius: 10px; }
.ic-top { display: flex; justify-content: space-between; align-items: center; font-size: 12px; font-weight: 600; color: var(--text-primary); }
.ic-sub { display: flex; justify-content: space-between; align-items: center; font-size: 10.5px; color: var(--text-secondary); margin-top: 3px; }
.c-up { color: var(--apple-green); }
.c-down { color: var(--apple-red); }
.c-flat { color: var(--text-secondary); }
.sqz-tag { background: var(--tint-purple); color: var(--apple-purple); border: 1px solid var(--tint-purple-border); font-size: 9.5px; font-weight: 700; padding: 0 5px; border-radius: 4px; }

.cfg-actions { display: flex; align-items: center; margin-bottom: 12px; }
.cfg-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(420px, 1fr)); gap: 12px; }
.sub-card { background: var(--bg-subtle) !important; }
.form-3 { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px 12px; }
.rule-switches { display: grid; grid-template-columns: repeat(auto-fit, minmax(195px, 1fr)); gap: 8px; }
</style>
