<template>
  <div class="page-section">
    <AdminPageHeader
      :title="activeTab === 'schedule' ? '定时调度 (Quartz Cron)' : '盘前与宏观'"
      :subtitle="activeTab === 'schedule' ? '配置亚盘 / 欧盘 / 美盘三盘前瞻自动生成时间与 Webhook 推送' : '跨资产宏观风向、三盘前瞻作战计划与全品种关键点位共振矩阵'"
      :icon="activeTab === 'schedule' ? 'Timer' : 'Compass'"
    >
      <template #tags>
        <el-tag :type="briefSched.enabled ? 'success' : 'info'" size="small" effect="plain">
          {{ briefSched.enabled ? '自动定时运行中' : '自动定时已关闭' }}
        </el-tag>
      </template>
      <template #actions>
        <el-button
          v-if="activeTab === 'briefing'"
          size="small"
          plain
          @click="setTab('schedule')"
        >
          配置定时调度 →
        </el-button>
        <el-button
          v-else
          size="small"
          plain
          @click="setTab('briefing')"
        >
          返回盘前与宏观
        </el-button>
      </template>
    </AdminPageHeader>

    <!-- LEVEL-3 VIEW A: BRIEFING & MACRO INTELLIGENCE (MONITORING DOMAIN) -->
    <template v-if="activeTab === 'briefing'">
      <MacroWindBar />

      <SessionBriefingPanel />

      <div class="accuracy-callout">
        <span class="hint-text">预测方向准确率、校准诊断与三维评估红线已统一归口至「量化研究 → 评估与红线」，避免跨页重复展示。</span>
        <el-button size="small" link type="primary" @click="router.push({ path: '/scorecard', query: { tab: 'overview' } })">
          前往评估与红线 →
        </el-button>
      </div>

      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">全品种关键点位共振与止损扫损区一览（H1 主结构基准）</span>
            <span class="hint-text">融合 Pivot / PDH-PDL / 心理整数关口 / VWAP / VPVR / EQH-EQL 等高扫损区</span>
          </div>
        </template>

      <el-table :data="keyLevelRows" stripe size="small" empty-text="暂无关键点位快照，请先执行一次行情同步或回测刷新">
        <el-table-column prop="symbol" label="品种" width="95">
          <template #default="{ row }"><b class="mono">{{ row.symbol }}</b></template>
        </el-table-column>
        <el-table-column label="现价 / 分水岭" width="175">
          <template #default="{ row }">
            <div class="mono">
              <span>{{ fmt(row.symbol, row.referencePrice) }}</span>
              <span style="color: var(--text-tertiary)"> / </span>
              <span style="color: var(--apple-purple)">{{ fmt(row.symbol, row.bullBearPivot) }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="最近上方强阻力带" min-width="240">
          <template #default="{ row }">
            <div v-if="row.topResistance" class="mono">
              <span style="color: var(--apple-red); font-weight: 700">{{ fmt(row.symbol, row.topResistance.centerPrice) }}</span>
              <span style="color: var(--text-secondary); margin-left: 6px; font-size: 11.5px">{{ row.topResistance.summary }}</span>
              <el-tag size="small" type="danger" effect="plain" style="margin-left: 6px">强度 {{ row.topResistance.strength }}</el-tag>
            </div>
            <span v-else class="hint-text">--</span>
          </template>
        </el-table-column>
        <el-table-column label="最近下方强支撑带" min-width="240">
          <template #default="{ row }">
            <div v-if="row.topSupport" class="mono">
              <span style="color: var(--apple-green); font-weight: 700">{{ fmt(row.symbol, row.topSupport.centerPrice) }}</span>
              <span style="color: var(--text-secondary); margin-left: 6px; font-size: 11.5px">{{ row.topSupport.summary }}</span>
              <el-tag size="small" type="success" effect="plain" style="margin-left: 6px">强度 {{ row.topSupport.strength }}</el-tag>
            </div>
            <span v-else class="hint-text">--</span>
          </template>
        </el-table-column>
        <el-table-column label="高概率扫损位" min-width="190">
          <template #default="{ row }">
            <div v-if="row.sweeps.length" style="display: flex; gap: 4px; flex-wrap: wrap">
              <el-tag
                v-for="sw in row.sweeps.slice(0, 2)"
                :key="sw.code + sw.price"
                size="small"
                :type="sw.role === 'SWEEP_HIGH' ? 'warning' : 'primary'"
                effect="dark"
                class="mono"
              >
                {{ sw.code.replace('SWEEP_', '') }} {{ fmt(row.symbol, sw.price) }}
              </el-tag>
            </div>
            <span v-else class="hint-text">--</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="95" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="jumpChart(row.symbol)">K线看位 →</el-button>
          </template>
        </el-table-column>
      </el-table>
      </el-card>
    </template>

    <!-- LEVEL-3 VIEW B: QUARTZ CRON SCHEDULER (SETTINGS DOMAIN) -->
    <el-card v-else shadow="never">
      <template #header>
        <div class="card-hdr" style="flex-wrap: wrap; gap: 8px">
          <div style="display: flex; align-items: center; gap: 8px">
            <span class="card-hdr-title">三盘前瞻全自动定时生成与推送（Quartz Cron · 北京时间）</span>
            <el-tag :type="briefSched.enabled ? 'success' : 'info'" size="small" effect="dark">
              {{ briefSched.enabled ? '自动定时运行中' : '已关闭自动定时' }}
            </el-tag>
          </div>
          <div style="display: flex; align-items: center; gap: 8px">
            <el-button size="small" plain :loading="loadingSched" @click="loadSchedStatus">刷新状态</el-button>
            <el-button size="small" type="primary" :loading="savingSched" @click="saveBriefSched">保存定时配置</el-button>
          </div>
        </div>
      </template>

      <div class="sched-grid">
        <div class="sched-form">
          <div class="sf-row">
            <el-switch v-model="briefSched.enabled" active-text="开启三盘定时自动生成" />
            <el-switch v-model="briefSched.pushWebhook" active-text="生成后自动推钉钉/飞书 Webhook" />
          </div>
          <div class="sf-inputs">
            <div class="sf-field">
              <label>自动生成品种</label>
              <el-select v-model="briefSched.symbols" multiple collapse-tags size="small" style="width: 240px">
                <el-option v-for="s in symbolOptions" :key="s" :label="s" :value="s" />
              </el-select>
            </div>
            <div class="sf-field">
              <label>亚盘 Cron (默认 08:30 BJT)</label>
              <el-input v-model="briefSched.asiaCron" size="small" class="mono" style="width: 150px" />
            </div>
            <div class="sf-field">
              <label>欧盘 Cron (默认 14:30 BJT)</label>
              <el-input v-model="briefSched.londonCron" size="small" class="mono" style="width: 150px" />
            </div>
            <div class="sf-field">
              <label>美盘 Cron (默认 20:00 BJT)</label>
              <el-input v-model="briefSched.newYorkCron" size="small" class="mono" style="width: 150px" />
            </div>
          </div>
        </div>

        <div class="sched-next mono">
          <div class="sn-item">
            <span class="sn-lbl">下次亚盘触发</span>
            <span class="sn-val">{{ formatIsoBjt(schedMeta?.nextAsiaFireUtcIso) }}</span>
          </div>
          <div class="sn-item">
            <span class="sn-lbl">下次欧盘触发</span>
            <span class="sn-val">{{ formatIsoBjt(schedMeta?.nextLondonFireUtcIso) }}</span>
          </div>
          <div class="sn-item">
            <span class="sn-lbl">下次美盘触发</span>
            <span class="sn-val">{{ formatIsoBjt(schedMeta?.nextNewYorkFireUtcIso) }}</span>
          </div>
          <div class="sn-item">
            <span class="sn-lbl">自动执行统计</span>
            <span class="sn-val">{{ schedMeta?.totalRuns ?? 0 }} 次 ({{ schedMeta?.lastStatus || 'IDLE' }})</span>
          </div>
        </div>
      </div>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import { apiRequest, formatBjt } from '@/api/client';
import { useUrlTab } from '@/composables/useUrlTab';
import { getErrorMessage, reportClientIssue } from '@/utils/diagnostics';
import type { IndicatorRadarKeyLevelZone, IndicatorRadarSymbolKeyLevels } from '@/types/alpharsix';
import AdminPageHeader from '@/components/AdminPageHeader.vue';
import MacroWindBar from '@/components/MacroWindBar.vue';
import SessionBriefingPanel from '@/components/SessionBriefingPanel.vue';

interface SessionBriefingSchedMeta {
  enabled?: boolean;
  pushWebhook?: boolean;
  timezone?: string;
  asiaCron?: string;
  londonCron?: string;
  newYorkCron?: string;
  symbols?: string[];
  nextAsiaFireUtcIso?: string | null;
  nextLondonFireUtcIso?: string | null;
  nextNewYorkFireUtcIso?: string | null;
  totalRuns?: number;
  lastStatus?: string;
}

const router = useRouter();
const store = useAlpharsixStore();
const { activeTab, setTab } = useUrlTab(['briefing', 'schedule'] as const, 'briefing');

const loadingSched = ref(false);
const savingSched = ref(false);
const schedMeta = ref<SessionBriefingSchedMeta | null>(null);

const briefSched = reactive({
  enabled: true,
  pushWebhook: true,
  timezone: 'Asia/Shanghai',
  asiaCron: '0 30 8 * * ?',
  londonCron: '0 30 14 * * ?',
  newYorkCron: '0 0 20 * * ?',
  symbols: ['XAUUSD'] as string[]
});

const symbolOptions = computed(() => {
  const s = new Set<string>(['XAUUSD', 'EURUSD', 'USDJPY', 'GBPJPY']);
  store.activeSymbols.forEach((x) => s.add(x));
  store.instruments.forEach((i) => i?.symbol && s.add(i.symbol));
  return Array.from(s);
});

const keyLevelRows = computed(() => {
  const klMap: Record<string, IndicatorRadarSymbolKeyLevels> = store.indicatorRadar?.keyLevelsBySymbol || {};
  return Object.entries(klMap).map(([sym, kl]) => {
    const zones: IndicatorRadarKeyLevelZone[] = kl?.confluenceZones || [];
    const refP = Number(kl?.referencePrice || 0);
    const resists = zones
      .filter((z) => z.role === 'RESISTANCE')
      .sort((a, b) => Math.abs(a.centerPrice - refP) - Math.abs(b.centerPrice - refP));
    const supports = zones
      .filter((z) => z.role === 'SUPPORT')
      .sort((a, b) => Math.abs(a.centerPrice - refP) - Math.abs(b.centerPrice - refP));
    return {
      symbol: sym,
      referencePrice: refP,
      bullBearPivot: Number(kl?.bullBearPivot || 0),
      topResistance: resists[0] || null,
      topSupport: supports[0] || null,
      sweeps: kl?.sweepZones || []
    };
  });
});

function fmt(symbol: string, v: number) {
  if (!Number.isFinite(v) || v <= 0) return '--';
  const inst = store.instruments.find((i) => i.symbol === symbol);
  const pip = inst?.pipSize;
  const dec = pip != null ? (pip >= 0.05 ? 2 : pip >= 0.005 ? 3 : 5) : (v > 50 ? 2 : 5);
  return v.toFixed(dec);
}

function formatIsoBjt(iso: string | null | undefined) {
  if (!iso) return '未调度';
  const ms = Date.parse(iso);
  return Number.isFinite(ms) ? `${formatBjt(ms)} BJT` : iso;
}

function jumpChart(sym: string) {
  store.selectedChartSymbol = sym;
  store.selectedChartTf = 'H1';
  router.push('/chart');
}

async function loadSchedStatus() {
  loadingSched.value = true;
  try {
    const res = await apiRequest<{ sessionBriefing?: SessionBriefingSchedMeta }>('/scheduler/status');
    const bs = res?.sessionBriefing;
    if (bs) {
      schedMeta.value = bs;
      briefSched.enabled = bs.enabled !== false;
      briefSched.pushWebhook = bs.pushWebhook !== false;
      briefSched.timezone = bs.timezone || 'Asia/Shanghai';
      briefSched.asiaCron = bs.asiaCron || '0 30 8 * * ?';
      briefSched.londonCron = bs.londonCron || '0 30 14 * * ?';
      briefSched.newYorkCron = bs.newYorkCron || '0 0 20 * * ?';
      briefSched.symbols = Array.isArray(bs.symbols) && bs.symbols.length ? [...bs.symbols] : ['XAUUSD'];
    }
  } catch (err: unknown) {
    reportClientIssue('IntelBriefingView:loadSchedStatus', err);
  } finally {
    loadingSched.value = false;
  }
}

async function saveBriefSched() {
  savingSched.value = true;
  try {
    const res = await apiRequest<{ sessionBriefing?: SessionBriefingSchedMeta }>('/scheduler/config', 'PUT', {
      sessionBriefing: {
        enabled: briefSched.enabled,
        pushWebhook: briefSched.pushWebhook,
        timezone: briefSched.timezone,
        asiaCron: briefSched.asiaCron.trim(),
        londonCron: briefSched.londonCron.trim(),
        newYorkCron: briefSched.newYorkCron.trim(),
        symbols: briefSched.symbols.length ? briefSched.symbols : ['XAUUSD']
      }
    });
    schedMeta.value = res?.sessionBriefing || schedMeta.value;
    ElMessage.success('三盘前瞻定时调度配置已保存并热生效');
  } catch (e: unknown) {
    ElMessage.error(`保存定时配置失败: ${getErrorMessage(e)}`);
  } finally {
    savingSched.value = false;
  }
}

onMounted(loadSchedStatus);
</script>

<style scoped>
.sched-grid {
  display: grid;
  grid-template-columns: 1.5fr 1fr;
  gap: 14px;
  align-items: center;
}
@media (max-width: 1100px) {
  .sched-grid { grid-template-columns: 1fr; }
}
.sched-form { display: flex; flex-direction: column; gap: 10px; }
.sf-row { display: flex; align-items: center; gap: 22px; flex-wrap: wrap; }
.sf-inputs { display: flex; align-items: flex-end; gap: 10px; flex-wrap: wrap; }
.sf-field { display: flex; flex-direction: column; gap: 4px; }
.sf-field label { font-size: 11px; color: var(--text-secondary); }
.sched-next {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 11px;
  padding: 11px 14px;
}
.sn-item { display: flex; flex-direction: column; gap: 2px; }
.sn-lbl { font-size: 10.5px; color: var(--text-tertiary); }
.sn-val { font-size: 12px; color: var(--apple-blue); font-weight: 600; }
.hint-text { font-size: 12px; color: var(--text-tertiary); }
.accuracy-callout {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 9px 14px;
  border-radius: 10px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
}
</style>
