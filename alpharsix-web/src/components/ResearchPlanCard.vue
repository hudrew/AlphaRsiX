<template>
  <el-card shadow="never" style="margin-top: 16px">
    <template #header>
      <div class="card-hdr">
        <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <span class="card-hdr-title">研究试点与券商结算参数配置（config/{{ fileName }}）</span>
          <el-tag v-if="configHash" size="small" type="info">Hash {{ configHash }}</el-tag>
          <el-tag size="small" :type="form.requireExplicitFinancingOnRollover ? 'warning' : 'success'">
            {{ form.requireExplicitFinancingOnRollover ? '已启用实盘隔夜费严格校验' : '通用默认模式' }}
          </el-tag>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <el-radio-group v-model="editMode" size="small">
            <el-radio-button value="form">可视化表单</el-radio-button>
            <el-radio-button value="yaml">YAML 源码</el-radio-button>
          </el-radio-group>
          <el-button size="small" :loading="loading" @click="loadPlan">刷新</el-button>
          <el-button size="small" @click="resetToGenericDefaults">恢复通用默认</el-button>
          <el-button size="small" type="primary" :loading="saving" @click="savePlan">保存配置</el-button>
        </div>
      </div>
    </template>

    <el-alert
      type="info"
      :closable="false"
      style="margin-bottom: 14px"
      title="默认采用券商中立通用参数（隔夜费 0、US_DST_EET / NY_17_V2）。接入具体券商时可在此直接填写真实隔夜费、节假日与统计门槛；保存前自动归档至 config/.history/ 支持回滚。"
    >
      <template #default>
        <div class="quick-links">
          <span>关联配置页：</span>
          <el-button link type="primary" size="small" @click="router.push('/instruments')">
            佣金 / 点差 / 滑点（品种规格）
          </el-button>
          <el-button link type="primary" size="small" @click="router.push('/mt5-trading')">
            MT5 Bridge Token / AUTO_ALPHARSIX
          </el-button>
          <el-button link type="primary" size="small" @click="router.push('/mt5-backtest')">
            MT5 回测 Agent Token / 时区
          </el-button>
        </div>
      </template>
    </el-alert>

    <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" style="margin-bottom: 12px" />

    <template v-if="editMode === 'form'">
      <el-form :model="form" label-position="top" size="small">
        <div class="section-label">1. 市场规则与费用口径</div>
        <div class="plan-grid">
          <el-form-item label="品种代码列表（逗号分隔）">
            <el-input v-model="symbolsText" placeholder="XAUUSD" />
          </el-form-item>
          <el-form-item label="计划版本标识 (version)">
            <el-input v-model="form.version" />
          </el-form-item>
          <el-form-item label="账户结算币种 (accountCurrency)">
            <el-input v-model="form.accountCurrency" placeholder="USD" />
          </el-form-item>
          <el-form-item label="资产类型 (instrumentType)">
            <el-select v-model="form.instrumentType" style="width: 100%">
              <el-option v-for="t in INSTRUMENT_TYPES" :key="t" :label="t" :value="t" />
            </el-select>
          </el-form-item>
          <el-form-item label="报价时钟 (clock)">
            <el-select v-model="form.clock" style="width: 100%">
              <el-option label="US_DST_EET（主流 ECN 纽约对齐）" value="US_DST_EET" />
              <el-option label="EU_DST_EET（欧洲冬夏令时）" value="EU_DST_EET" />
              <el-option label="UTC（纯 UTC / Dukascopy / Exness）" value="UTC" />
            </el-select>
          </el-form-item>
          <el-form-item label="交易日历 (calendar)">
            <el-select v-model="form.calendar" style="width: 100%">
              <el-option label="NY_17_V2（纽约 17:00 日切）" value="NY_17_V2" />
              <el-option label="UTC_22_V2（UTC 22:00 日切）" value="UTC_22_V2" />
              <el-option label="UTC_00（7×24 UTC 00:00）" value="UTC_00" />
            </el-select>
          </el-form-item>
          <el-form-item label="费用模型 (feeModel)">
            <el-select v-model="form.feeModel" style="width: 100%">
              <el-option label="PER_LOT（每手固定美元佣金）" value="PER_LOT" />
              <el-option label="BPS_OF_NOTIONAL（名义额万分比）" value="BPS_OF_NOTIONAL" />
            </el-select>
          </el-form-item>
          <el-form-item label="比例手续费 (feeBps)">
            <el-input-number v-model="form.feeBps" :min="0" :step="0.5" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="交易税费 (taxBps)">
            <el-input-number v-model="form.taxBps" :min="0" :step="0.5" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="默认下单数量 / 手数 (quantity)">
            <el-input-number v-model="form.quantity" :min="0.01" :step="0.5" :precision="2" style="width: 100%" />
          </el-form-item>
        </div>

        <div class="section-label" style="display: flex; justify-content: space-between; align-items: center">
          <span>交叉盘汇率折算映射 (fxPairs，非账户币计价时生效，如 JPY → USDJPY)</span>
          <el-button size="small" @click="addFxPair">+ 新增汇率映射</el-button>
        </div>
        <el-table v-if="fxPairRows.length" :data="fxPairRows" size="small" stripe style="margin-bottom: 10px">
          <el-table-column label="报价货币 (Quote CCY)" width="180">
            <template #default="{ row }">
              <el-input v-model="row.currency" size="small" placeholder="JPY" />
            </template>
          </el-table-column>
          <el-table-column label="对应汇率品种 (FX Symbol)" min-width="200">
            <template #default="{ row }">
              <el-input v-model="row.symbol" size="small" placeholder="USDJPY" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="76" align="center">
            <template #default="{ $index }">
              <el-button link type="danger" size="small" @click="fxPairRows.splice($index, 1)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>

        <div class="section-label">2. 隔夜融资（Swap）参数（默认 0 为通用中立口径）</div>
        <div class="plan-grid">
          <el-form-item label="多头隔夜费 (USD/手/日，负数为支出)">
            <el-input-number v-model="form.financingLongPerLotPerDayUsd" :step="1" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="空头隔夜费 (USD/手/日，正数为收益)">
            <el-input-number v-model="form.financingShortPerLotPerDayUsd" :step="1" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="三倍隔夜费日 (financingTripleDay)">
            <el-select v-model="form.financingTripleDay" clearable placeholder="无三倍日" style="width: 100%">
              <el-option v-for="d in WEEKDAYS" :key="d" :label="d" :value="d" />
            </el-select>
          </el-form-item>
          <el-form-item label="跨日强制要求已配隔夜费">
            <el-switch v-model="form.requireExplicitFinancingOnRollover" active-text="严格拒算" inactive-text="通用放行" />
          </el-form-item>
        </div>

        <div class="section-label">3. 执行延迟与统计检验门槛</div>
        <div class="plan-grid">
          <el-form-item label="执行延迟 (delayMs)">
            <el-input-number v-model="form.delayMs" :min="0" :max="299999" :step="50" style="width: 100%" />
          </el-form-item>
          <el-form-item label="报价最大陈旧 (maxAgeMs)">
            <el-input-number v-model="form.maxAgeMs" :min="1" :max="299999" :step="500" style="width: 100%" />
          </el-form-item>
          <el-form-item label="ATR 对称屏障倍数 (barrierAtr)">
            <el-input-number v-model="form.barrierAtr" :min="0.1" :step="0.1" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="最小经济增量 (minEconomicDeltaBp)">
            <el-input-number v-model="form.minEconomicDeltaBp" :min="0" :step="0.5" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="最低有效日块 (minimumBlocks)">
            <el-input-number v-model="form.minimumBlocks" :min="2" :step="10" style="width: 100%" />
          </el-form-item>
          <el-form-item label="单组最低样本 (minimumGroup)">
            <el-input-number v-model="form.minimumGroup" :min="2" :step="10" style="width: 100%" />
          </el-form-item>
          <el-form-item label="最低覆盖率 (minimumCoverage)">
            <el-input-number v-model="form.minimumCoverage" :min="0" :max="1" :step="0.05" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="显著性水平 (alphaLevel)">
            <el-input-number v-model="form.alphaLevel" :min="0.001" :max="0.5" :step="0.01" :precision="3" style="width: 100%" />
          </el-form-item>
          <el-form-item label="Bootstrap 抽样次数 (draws)">
            <el-input-number v-model="form.draws" :min="100" :step="500" style="width: 100%" />
          </el-form-item>
          <el-form-item label="随机种子 (seed)">
            <el-input-number v-model="form.seed" :min="0" :step="1" style="width: 100%" />
          </el-form-item>
          <el-form-item label="有效重采样比例下限 (minValidBootstrapRatio)">
            <el-input-number v-model="form.minValidBootstrapRatio" :min="0.1" :max="1" :step="0.01" :precision="2" style="width: 100%" />
          </el-form-item>
          <el-form-item label="静态时段基线 UTC 小时 (staticSessionUtcHours)" style="grid-column: span 2">
            <el-select v-model="form.staticSessionUtcHours" multiple collapse-tags collapse-tags-tooltip style="width: 100%">
              <el-option v-for="h in UTC_HOURS" :key="h" :label="`${String(h).padStart(2, '0')}:00 UTC`" :value="h" />
            </el-select>
          </el-form-item>
        </div>

        <div class="section-label" style="display: flex; justify-content: space-between; align-items: center">
          <span>4. 节假日与提前收市区间（UTC ISO，左闭右开）</span>
          <el-button size="small" @click="addClosure">+ 新增休市区间</el-button>
        </div>
        <el-table :data="closureRows" size="small" stripe empty-text="暂无自定义休市区间">
          <el-table-column label="开始时间 (UTC ISO)" min-width="205">
            <template #default="{ row }">
              <el-input v-model="row.startIso" size="small" placeholder="2026-12-25T00:00:00Z" />
            </template>
          </el-table-column>
          <el-table-column label="结束时间 (UTC ISO)" min-width="205">
            <template #default="{ row }">
              <el-input v-model="row.endIso" size="small" placeholder="2026-12-25T23:00:00Z" />
            </template>
          </el-table-column>
          <el-table-column label="原因说明" min-width="180">
            <template #default="{ row }">
              <el-input v-model="row.reason" size="small" placeholder="Christmas Day" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="76" align="center">
            <template #default="{ $index }">
              <el-button link type="danger" size="small" @click="closureRows.splice($index, 1)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-form>
    </template>

    <template v-else>
      <el-input
        v-model="rawYaml"
        type="textarea"
        :rows="18"
        style="font-family: ui-monospace, SFMono-Regular, Menlo, monospace"
      />
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { apiRequest } from '@/api/client';

interface MarketClosure {
  startMs: number;
  endMs: number;
  reason: string;
}

interface ResearchPlanDto {
  symbols: string[];
  version: string;
  hours: number;
  delayMs: number;
  maxAgeMs: number;
  gapMs: number;
  quantity: number;
  barrierAtr: number;
  fxSymbol?: string | null;
  seed: number;
  draws: number;
  minimumBlocks: number;
  minimumGroup: number;
  minimumCoverage: number;
  accountCurrency: string;
  fxPairs?: Record<string, string>;
  feeModel: string;
  feeBps: number;
  clock: string;
  calendar: string;
  instrumentType: string;
  marketClosures: MarketClosure[];
  taxBps: number;
  financingLongPerLotPerDayUsd: number;
  financingShortPerLotPerDayUsd: number;
  financingTripleDay: string | null;
  requireExplicitFinancingOnRollover: boolean;
  minEconomicDeltaBp: number;
  staticSessionUtcHours: number[];
  alphaLevel: number;
  minValidBootstrapRatio: number;
}

interface PlanApiResponse {
  config: ResearchPlanDto;
  rawYaml: string;
  configHash: string;
  fileName: string;
}

const INSTRUMENT_TYPES = ['SPOT', 'FUTURES', 'EQUITY', 'ETF', 'PERP'];
const WEEKDAYS = ['MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY'];
const UTC_HOURS = Array.from({ length: 24 }, (_, i) => i);

const router = useRouter();
const editMode = ref<'form' | 'yaml'>('form');
const loading = ref(false);
const saving = ref(false);
const loadError = ref('');
const fileName = ref('xauusd-pilot-real.yaml');
const configHash = ref('');
const rawYaml = ref('');
const symbolsText = ref('XAUUSD');
const fxPairRows = ref<Array<{ currency: string; symbol: string }>>([]);
const closureRows = ref<Array<{ startIso: string; endIso: string; reason: string }>>([]);

const form = reactive<ResearchPlanDto>({
  symbols: ['XAUUSD'],
  version: 'alpha-001-xauusd-real-v1',
  hours: 72,
  delayMs: 250,
  maxAgeMs: 5000,
  gapMs: 300000,
  quantity: 1,
  barrierAtr: 1.5,
  fxSymbol: null,
  seed: 1729,
  draws: 2000,
  minimumBlocks: 60,
  minimumGroup: 50,
  minimumCoverage: 0.1,
  accountCurrency: 'USD',
  fxPairs: {},
  feeModel: 'PER_LOT',
  feeBps: 0,
  clock: 'US_DST_EET',
  calendar: 'NY_17_V2',
  instrumentType: 'SPOT',
  marketClosures: [],
  taxBps: 0,
  financingLongPerLotPerDayUsd: 0,
  financingShortPerLotPerDayUsd: 0,
  financingTripleDay: 'WEDNESDAY',
  requireExplicitFinancingOnRollover: false,
  minEconomicDeltaBp: 2.0,
  staticSessionUtcHours: [7, 8, 9, 10, 11, 12, 13, 14, 15, 16],
  alphaLevel: 0.05,
  minValidBootstrapRatio: 0.95,
});

function msToIso(ms: number): string {
  return new Date(ms).toISOString().replace('.000Z', 'Z');
}

function applyPlan(cfg: ResearchPlanDto) {
  Object.assign(form, {
    ...cfg,
    financingLongPerLotPerDayUsd: Number(cfg.financingLongPerLotPerDayUsd ?? 0),
    financingShortPerLotPerDayUsd: Number(cfg.financingShortPerLotPerDayUsd ?? 0),
    feeBps: Number(cfg.feeBps ?? 0),
    taxBps: Number(cfg.taxBps ?? 0),
    minEconomicDeltaBp: Number(cfg.minEconomicDeltaBp ?? 0),
    alphaLevel: Number(cfg.alphaLevel ?? 0.05),
    minValidBootstrapRatio: Number(cfg.minValidBootstrapRatio ?? 0.95),
    financingTripleDay: cfg.financingTripleDay || null,
    requireExplicitFinancingOnRollover: Boolean(cfg.requireExplicitFinancingOnRollover),
  });
  symbolsText.value = (cfg.symbols || ['XAUUSD']).join(', ');
  fxPairRows.value = Object.entries(cfg.fxPairs || {}).map(([currency, symbol]) => ({ currency, symbol }));
  closureRows.value = (cfg.marketClosures || []).map((c) => ({
    startIso: msToIso(c.startMs),
    endIso: msToIso(c.endMs),
    reason: c.reason || '',
  }));
}

function addFxPair() {
  fxPairRows.value.push({ currency: 'JPY', symbol: 'USDJPY' });
}

function addClosure() {
  closureRows.value.push({
    startIso: '2026-12-25T00:00:00Z',
    endIso: '2026-12-25T23:00:00Z',
    reason: 'Holiday Closure',
  });
}

function resetToGenericDefaults() {
  applyPlan({
    ...form,
    symbols: ['XAUUSD'],
    version: 'alpha-001-xauusd-real-v1',
    accountCurrency: 'USD',
    feeModel: 'PER_LOT',
    feeBps: 0,
    taxBps: 0,
    clock: 'US_DST_EET',
    calendar: 'NY_17_V2',
    instrumentType: 'SPOT',
    financingLongPerLotPerDayUsd: 0,
    financingShortPerLotPerDayUsd: 0,
    financingTripleDay: 'WEDNESDAY',
    requireExplicitFinancingOnRollover: false,
    minEconomicDeltaBp: 2.0,
    minimumBlocks: 60,
    minimumGroup: 50,
    minimumCoverage: 0.1,
    alphaLevel: 0.05,
    draws: 2000,
    marketClosures: form.marketClosures,
  });
  ElMessage.info('已重置为券商中立通用默认参数（点击「保存配置」生效）');
}

async function loadPlan() {
  loading.value = true;
  loadError.value = '';
  try {
    const resp = await apiRequest<PlanApiResponse>('/research/plan');
    fileName.value = resp.fileName || 'xauusd-pilot-real.yaml';
    configHash.value = resp.configHash || '';
    rawYaml.value = resp.rawYaml || '';
    if (resp.config) applyPlan(resp.config);
  } catch (e) {
    loadError.value = e instanceof Error ? e.message : '加载研究计划配置失败';
  } finally {
    loading.value = false;
  }
}

async function savePlan() {
  saving.value = true;
  try {
    let payload: Record<string, unknown>;
    if (editMode.value === 'yaml') {
      payload = { rawYaml: rawYaml.value };
    } else {
      const symbols = symbolsText.value
        .split(/[,\s]+/)
        .map((s) => s.trim().toUpperCase())
        .filter(Boolean);
      if (!symbols.length) {
        ElMessage.warning('请至少填写一个品种代码');
        return;
      }
      const closures: MarketClosure[] = [];
      for (const row of closureRows.value) {
        const startMs = Date.parse(row.startIso.trim());
        const endMs = Date.parse(row.endIso.trim());
        if (!Number.isFinite(startMs) || !Number.isFinite(endMs) || startMs >= endMs || !row.reason.trim()) {
          ElMessage.warning(`休市区间无效：${row.startIso} ~ ${row.endIso}`);
          return;
        }
        closures.push({ startMs, endMs, reason: row.reason.trim() });
      }
      const fxPairs: Record<string, string> = {};
      for (const row of fxPairRows.value) {
        const ccy = row.currency.trim().toUpperCase();
        const sym = row.symbol.trim().toUpperCase();
        if (ccy && sym) fxPairs[ccy] = sym;
      }
      payload = {
        config: {
          ...form,
          symbols,
          fxPairs,
          accountCurrency: (form.accountCurrency || 'USD').trim().toUpperCase(),
          financingTripleDay: form.financingTripleDay || null,
          marketClosures: closures,
        },
      };
    }
    const saved = await apiRequest<PlanApiResponse>('/research/plan', 'PUT', payload);
    configHash.value = saved.configHash || '';
    rawYaml.value = saved.rawYaml || '';
    if (saved.config) applyPlan(saved.config);
    ElMessage.success(`已保存至 config/${fileName.value}（旧版本已自动备份）`);
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存研究计划配置失败');
  } finally {
    saving.value = false;
  }
}

onMounted(() => {
  void loadPlan();
});
</script>

<style scoped>
.section-label {
  font-size: 13px;
  font-weight: 600;
  margin: 12px 0 8px;
}
.plan-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 8px 14px;
}
.quick-links {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 4px;
  font-size: 12px;
}
</style>
