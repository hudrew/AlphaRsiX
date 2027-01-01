<template>
  <div>
    <div class="outlook-toolbar">
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <span class="lbl">联动品种：</span>
        <el-select
          :model-value="selectedSymbol"
          size="small"
          style="width: 120px"
          @update:model-value="(val: string) => $emit('update:selectedSymbol', val)"
          @change="$emit('reload-outlook')"
        >
          <el-option v-for="sym in symbolOptions" :key="sym" :label="sym" :value="sym" />
        </el-select>

        <span class="lbl">预判目标事件：</span>
        <el-select
          :model-value="selectedEventId"
          size="small"
          style="width: 380px"
          placeholder="自动选择最近高危事件"
          clearable
          @update:model-value="(val: string) => $emit('update:selectedEventId', val || '')"
          @change="$emit('reload-outlook')"
        >
          <el-option
            v-for="ev in symbolRelatedEvents"
            :key="ev.eventId"
            :label="`[${formatBjtShort(ev.eventUtcMs)}] ${ev.importance} · ${ev.eventName}`"
            :value="ev.eventId || ''"
          />
        </el-select>
      </div>

      <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
        <el-button
          size="small"
          class="apple-ai-btn"
          :loading="aiLoading"
          :disabled="!outlook?.targetEvent"
          @click="outlook?.targetEvent && $emit('run-ai-impact', outlook.targetEvent)"
        >
          ✦ AI 语义冲击深度评估
        </el-button>
        <el-button size="small" plain @click="$emit('jump-chart', selectedSymbol, 'H1')">看 H1 K线 →</el-button>
        <el-button size="small" plain @click="$emit('open-radar')">指标雷达 →</el-button>
      </div>
    </div>

    <div class="manual-sim-box">
      <span class="lbl">手动事件冲击模拟：</span>
      <el-select v-model="simForm.currency" size="small" style="width: 86px">
        <el-option v-for="c in ['USD', 'EUR', 'GBP', 'JPY', 'AUD', 'CAD', 'CHF']" :key="c" :label="c" :value="c" />
      </el-select>
      <el-input
        v-model="simForm.eventName"
        size="small"
        placeholder="输入任意事件名，如 US Non-Farm Payrolls (NFP) / CPI"
        style="flex: 1; min-width: 220px"
      />
      <el-input v-model="simForm.actual" size="small" placeholder="实值(可选)" style="width: 96px" />
      <el-input v-model="simForm.forecast" size="small" placeholder="预期(可选)" style="width: 96px" />
      <el-button size="small" type="primary" plain :loading="aiLoading" @click="$emit('run-manual-impact')">
        模拟冲击与黑窗
      </el-button>
    </div>

    <div v-for="meeting in outlook?.meetingsWithoutReleaseTime || []" :key="meeting.bank + meeting.localDate" class="muted-2xs">
      {{ meeting.bank }} 决议日：{{ meeting.localDate }}（东京时间；会后公布，无固定时刻）
    </div>

    <el-alert
      v-if="outlook?.targetEvent?.source === 'TEMPLATE'"
      type="info"
      title="当前为兜底日程，建议同步真实日历"
      :closable="false"
    />
    <el-alert
      v-else-if="outlook?.postEventVerdict?.published"
      :type="outlook.postEventVerdict.alignedWithTechnical ? 'success' : 'warning'"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
      :title="outlook.postEventVerdict.summary || ''"
    />

    <div v-if="aiNewsResult" class="ai-impact-box">
      <div class="ai-impact-top">
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <el-tag effect="dark" :type="aiNewsResult.severity === 'EXTREME' ? 'danger' : 'warning'" size="small">
            AI 冲击等级: {{ aiNewsResult.severity }}
          </el-tag>
          <el-tag effect="dark" type="info" size="small" class="mono">
            建议黑窗: 前 {{ aiNewsResult.recommendedBlackoutBeforeSec }}s / 后 {{ aiNewsResult.recommendedBlackoutAfterSec }}s
          </el-tag>
          <el-tag effect="plain" size="small">
            宏观偏向: {{ DIR_CN[aiNewsResult.macroBias] || aiNewsResult.macroBias }}
          </el-tag>
        </div>
        <el-button link size="small" @click="$emit('clear-ai-result')">关闭 ✕</el-button>
      </div>
      <div class="ai-impact-text">{{ aiNewsResult.impactSummary }}</div>
    </div>

    <div v-if="outlook" class="outlook-grid">
      <div class="panel-box">
        <div class="panel-hdr">
          <span>{{ selectedSymbol }} 事件前多周期技术面态势（实时联动指标引擎）</span>
          <el-tag
            size="small"
            effect="dark"
            :type="outlook.technicalBias === 'BULLISH' ? 'success' : (outlook.technicalBias === 'BEARISH' ? 'danger' : 'info')"
          >
            {{ outlook.technicalBiasLabel }}
          </el-tag>
        </div>

        <div class="levels-strip mono">
          <div class="lvl-card res">
            <span class="lvl-lbl">H1 VAH 阻力位</span>
            <span class="lvl-val">{{ formatSymbolPrice(outlook.keyLevels?.vahResistance, selectedSymbol) }}</span>
          </div>
          <div class="lvl-card poc">
            <span class="lvl-lbl">H1 POC 筹码中枢</span>
            <span class="lvl-val">{{ formatSymbolPrice(outlook.keyLevels?.pocPivot, selectedSymbol) }}</span>
          </div>
          <div class="lvl-card live">
            <span class="lvl-lbl">当前现价</span>
            <span class="lvl-val">{{ formatSymbolPrice(outlook.keyLevels?.livePrice, selectedSymbol) }}</span>
          </div>
          <div class="lvl-card sup">
            <span class="lvl-lbl">H1 VAL 支撑位</span>
            <span class="lvl-val">{{ formatSymbolPrice(outlook.keyLevels?.valSupport, selectedSymbol) }}</span>
          </div>
        </div>

        <div v-if="outlook.historicalImpact?.status === 'REVIEWED_HISTORY'" class="hist-impact-box">
          <div class="hist-impact-hdr">
            <b class="hist-impact-title">历史冲击参考 · {{ outlook.historicalImpact.profileName }}</b>
            <span class="mono hist-impact-nums">样本 {{ outlook.historicalImpact.sampleCount }} 个</span>
          </div>
          <div class="hist-impact-note">
            15m 中位 / P90：{{ Number(outlook.historicalImpact.median15mPips).toFixed(1) }} /
            {{ Number(outlook.historicalImpact.p9015mPips).toFixed(1) }}p ·
            1h 中位 / P90：{{ Number(outlook.historicalImpact.median1hPips).toFixed(1) }} /
            {{ Number(outlook.historicalImpact.p901hPips).toFixed(1) }}p ·
            双扫率 15m / 1h：{{ Number(outlook.historicalImpact.dualSweep15mPct).toFixed(1) }}% /
            {{ Number(outlook.historicalImpact.dualSweep1hPct).toFixed(1) }}%
          </div>
        </div>
        <div v-else class="hist-impact-note">暂无经核验的同品种、同类历史事件样本</div>

        <el-empty
          v-if="!outlook.hasLiveIndicatorData"
          description="暂无活跃指标快照，请先点击顶栏「同步免费行情」或提交回测任务"
        />
        <el-table v-else :data="outlook.timeframeBreakdown || []" size="small" stripe max-height="320">
          <el-table-column label="周期" width="66">
            <template #default="{ row }"><b>{{ tfLabel(row.timeframe) }}</b></template>
          </el-table-column>
          <el-table-column label="行情状态" width="118">
            <template #default="{ row }">
              <span class="mini-reg" :class="`reg-tag-${row.alpharsix}`">
                {{ DIR_ICON[row.dir] || '—' }} {{ ALPHARSIX_CN[row.alpharsix] || row.alpharsix }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="EMA排列" width="84">
            <template #default="{ row }">
              <span :class="row.emaAlignment === 'BULL_ALIGNED' ? 'c-up' : (row.emaAlignment === 'BEAR_ALIGNED' ? 'c-down' : 'c-flat')">
                {{ row.emaAlignment === 'BULL_ALIGNED' ? '▲ 多头' : (row.emaAlignment === 'BEAR_ALIGNED' ? '▼ 空头' : '— 交织') }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="RSI(14)" width="76">
            <template #default="{ row }">
              <span class="mono" :style="{ color: rsiColor(row.rsi14) }">{{ Number(row.rsi14).toFixed(1) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="MACD柱" width="86">
            <template #default="{ row }">
              <span class="mono" :class="row.macdHist >= 0 ? 'c-up' : 'c-down'">
                {{ row.macdHist >= 0 ? '+' : '' }}{{ Number(row.macdHist).toFixed(3) }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="BOLL/蓄势" min-width="95">
            <template #default="{ row }">
              <span v-if="row.bollSqueeze" class="sqz-pill">收口蓄势</span>
              <span v-else class="mono c-flat">BW {{ Number(row.bollWidthPct).toFixed(2) }}%</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="panel-box">
        <div class="panel-hdr">
          <span>事件前情景推演矩阵（基本面预期差 × 实时技术面）</span>
          <span v-if="outlook.targetEvent" class="mono muted-xs">
            {{ formatBjtShort(outlook.targetEvent.eventUtcMs) }} BJT
          </span>
        </div>

        <div v-if="outlook.targetEvent" class="target-ev-strip">
          <div>
            <b>{{ outlook.targetEvent.eventName }}</b>
            <span class="mono muted-xs" style="margin-left: 8px">
              预期: {{ outlook.targetEvent.forecast || '待定' }} · 前值: {{ outlook.targetEvent.previous || '--' }}
              <template v-if="outlook.targetEvent.actual">
                · 实值: <b style="color: var(--apple-blue)">{{ outlook.targetEvent.actual }}</b>
              </template>
            </span>
          </div>
          <el-tag size="small" effect="plain" :type="goldModeTagType(outlook.targetEvent.goldImpactMode)">
            {{ goldModeLabel(outlook.targetEvent.goldImpactMode) }}
          </el-tag>
        </div>

        <div class="scenario-list">
          <div
            v-for="sc in outlook.scenarios || []"
            :key="sc.key"
            class="scenario-card"
            :class="`tone-${sc.tone}`"
          >
            <div class="sc-top">
              <span class="sc-title">{{ sc.title }}</span>
              <el-tag
                size="small"
                effect="dark"
                :type="sc.tone === 'bull' ? 'success' : (sc.tone === 'bear' ? 'danger' : 'warning')"
              >
                {{ sc.verdictTag }}
              </el-tag>
            </div>
            <div class="sc-trigger">触发条件：{{ sc.trigger }}</div>
            <div class="sc-body">{{ sc.analysis }}</div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ALPHARSIX_CN, DIR_CN, DIR_ICON, tfLabel } from '@/api/client';
import type { CalendarEvent } from '@/types/alpharsix';
import {
  formatBjtShort,
  formatSymbolPrice,
  goldModeLabel,
  goldModeTagType,
  rsiColor,
  type AiNewsImpactInput,
  type AiNewsImpactResult,
  type CalendarOutlookData,
  type ManualSimFormState
} from './calendarHelpers';

defineProps<{
  selectedSymbol: string;
  selectedEventId: string;
  symbolOptions: string[];
  symbolRelatedEvents: CalendarEvent[];
  outlook: CalendarOutlookData | null;
  aiNewsResult: AiNewsImpactResult | null;
  aiLoading: boolean;
  simForm: ManualSimFormState;
}>();

defineEmits<{
  'update:selectedSymbol': [symbol: string];
  'update:selectedEventId': [eventId: string];
  'reload-outlook': [];
  'run-ai-impact': [ev: AiNewsImpactInput];
  'run-manual-impact': [];
  'clear-ai-result': [];
  'jump-chart': [symbol: string, timeframe: string];
  'open-radar': [];
}>();
</script>

<style scoped>
.outlook-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.manual-sim-box {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 9px 12px;
  margin-bottom: 12px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}
.lbl { font-size: 12px; color: var(--text-secondary); font-weight: 500; }
.muted-xs { font-size: 11.5px; color: var(--text-secondary); }
.muted-2xs { font-size: 11px; color: var(--text-tertiary); }

.ai-impact-box {
  background: var(--tint-purple);
  border: 1px solid var(--tint-purple-border);
  border-radius: 12px;
  padding: 11px 14px;
  margin-bottom: 12px;
}
.ai-impact-top { display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px; }
.ai-impact-text { font-size: 12.5px; color: var(--text-primary); line-height: 1.55; }

.hist-impact-box {
  margin: 4px 0;
  padding: 10px 12px;
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  font-size: 12px;
}
.hist-impact-hdr { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 4px; }
.hist-impact-title { color: var(--apple-orange); }
.hist-impact-nums { color: var(--apple-blue); }
.hist-impact-note { color: var(--text-secondary); line-height: 1.5; }

.sqz-pill {
  display: inline-block;
  font-size: 11px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 6px;
  background: var(--tint-purple);
  color: var(--apple-purple);
  border: 1px solid var(--tint-purple-border);
}

.outlook-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(460px, 1fr));
  gap: 14px;
}
.panel-box {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 12px;
  padding: 13px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.panel-hdr {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.levels-strip {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
}
.lvl-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.lvl-card.res { border-top: 2px solid var(--apple-red); }
.lvl-card.poc { border-top: 2px solid var(--apple-orange); }
.lvl-card.live { border-top: 2px solid var(--apple-blue); }
.lvl-card.sup { border-top: 2px solid var(--apple-green); }
.lvl-lbl { font-size: 10.5px; color: var(--text-tertiary); }
.lvl-val { font-size: 13.5px; font-weight: 700; color: var(--text-primary); }

.mini-reg {
  display: inline-block;
  font-size: 11px;
  padding: 2px 7px;
  border-radius: 6px;
  white-space: nowrap;
}
.c-up { color: var(--apple-green); font-weight: 600; }
.c-down { color: var(--apple-red); font-weight: 600; }
.c-flat { color: var(--text-secondary); }

.target-ev-strip {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 9px 12px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--text-primary);
}
.scenario-list { display: flex; flex-direction: column; gap: 10px; }
.scenario-card {
  background: var(--bg-card);
  border: 1px solid var(--border-hairline);
  border-left: 3px solid var(--apple-blue);
  border-radius: 11px;
  padding: 11px 13px;
}
.scenario-card.tone-bull { border-left-color: var(--apple-green); }
.scenario-card.tone-bear { border-left-color: var(--apple-red); }
.scenario-card.tone-warn { border-left-color: var(--apple-orange); }
.sc-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 4px; }
.sc-title { font-size: 13px; font-weight: 600; color: var(--text-primary); }
.sc-trigger { font-size: 11.5px; color: var(--text-secondary); margin-bottom: 5px; }
.sc-body { font-size: 12.5px; color: var(--text-primary); line-height: 1.55; }
</style>
