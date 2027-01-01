<template>
  <el-drawer
    :model-value="visible"
    size="min(1180px, 95vw)"
    destroy-on-close
    @update:model-value="$emit('update:visible', $event)"
  >
    <template #header>
      <div class="drawer-hdr-row">
        <div class="drawer-hdr-left">
          <span class="drawer-hdr-title">{{ detail?.summary?.name || '回测存档深度复盘' }}</span>
          <el-tag
            v-if="detail?.summary"
            size="small"
            :type="detail.summary.archiveMode === 'MANUAL' ? 'primary' : 'success'"
            effect="plain"
          >
            {{ detail.summary.archiveMode === 'MANUAL' ? '手动存档' : '自动存档' }} · {{ detail.summary.source }}
          </el-tag>
        </div>
        <el-radio-group :model-value="mode" size="small" @change="(v: string | number | boolean | undefined) => $emit('update:mode', v === 'ai' ? 'ai' : 'report')">
          <el-radio-button value="report">深度复盘报告</el-radio-button>
          <el-radio-button value="ai">AI 诊断与修改建议</el-radio-button>
        </el-radio-group>
      </div>
    </template>

    <div v-if="!detail" class="empty-hint">
      <el-empty description="未选择存档" />
    </div>

    <!-- MODE A: DEEP REPORT DETAIL -->
    <div v-else-if="mode === 'report'" class="detail-stack">
      <div class="detail-banner">
        <div>
          <div class="detail-meta mono">
            EA: {{ detail.summary.eaName }} · {{ detail.summary.symbol }} {{ detail.summary.timeframe }}
            · {{ detail.summary.periodRange || '--' }} · {{ detail.summary.modelingMode }}
          </div>
        </div>
        <div class="hdr-actions">
          <el-button size="small" type="success" @click="$emit('update:mode', 'ai')">进入 AI 诊断与建议</el-button>
          <el-button size="small" @click="$emit('clone-runner')">复用参数复跑</el-button>
          <el-button size="small" @click="$emit('export-zip', detail.summary.archiveId)">导出归档 ZIP</el-button>
        </div>
      </div>

      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-lbl">总净利润</div>
          <div class="kpi-val mono" :class="detail.summary.metrics.netProfit >= 0 ? 'pos' : 'neg'">
            {{ fmtUsd(detail.summary.metrics.netProfit) }}
          </div>
          <div class="kpi-sub mono">
            毛利 {{ fmtUsd(detail.summary.metrics.grossProfit) }} / 毛损 {{ fmtUsd(detail.summary.metrics.grossLoss) }}
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-lbl">盈利因子 (PF) / 期望</div>
          <div class="kpi-val mono">{{ detail.summary.metrics.profitFactor.toFixed(2) }}</div>
          <div class="kpi-sub mono">单笔期望 {{ fmtUsd(detail.summary.metrics.expectedPayoff) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-lbl">最大净值回撤 / MC 95%</div>
          <div class="kpi-val mono neg">{{ detail.summary.metrics.maxEquityDrawdownPct.toFixed(1) }}%</div>
          <div class="kpi-sub mono">蒙特卡洛 95% 分位: {{ (detail.diagnostics?.monteCarloDd95Pct || 0).toFixed(1) }}%</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-lbl">恢复因子 / 夏普比率</div>
          <div class="kpi-val mono">
            {{ detail.summary.metrics.recoveryFactor.toFixed(2) }} / {{ detail.summary.metrics.sharpeRatio.toFixed(2) }}
          </div>
          <div class="kpi-sub mono">LR 相关性: {{ detail.summary.metrics.lrCorrelation.toFixed(2) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-lbl">胜率 / 盈亏比</div>
          <div class="kpi-val mono">
            {{ detail.summary.metrics.winRatePct.toFixed(1) }}% · {{ detail.summary.metrics.payoffRatio.toFixed(2) }}
          </div>
          <div class="kpi-sub mono">
            总交易 {{ detail.summary.metrics.totalTrades }} 笔 · 最大连亏 {{ detail.summary.metrics.maxConsecutiveLosses }}
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-lbl">尾部亏损 / 持仓处置比</div>
          <div class="kpi-val mono">{{ (detail.diagnostics?.top5LossSharePct || 0).toFixed(1) }}%</div>
          <div class="kpi-sub mono">亏/赢持仓时长比: {{ (detail.diagnostics?.holdTimeDispositionRatio || 1).toFixed(2) }}x</div>
        </div>
      </div>

      <Mt5BacktestReportCharts
        :initial-deposit="detail.summary.metrics.initialDeposit"
        :equity-curve="detail.equityCurve || []"
        :diagnostics="detail.diagnostics || {}"
        :optimization-passes="detail.optimizationPasses || []"
      />

      <div class="two-col">
        <el-card shadow="never">
          <template #header>
            <div class="card-hdr">
              <span class="card-hdr-title">跨引擎联动：平台 5 状态行情归因（只读对齐）</span>
              <el-tag size="small" :type="detail.alpharsixAttribution?.available ? 'success' : 'info'">
                {{ detail.alpharsixAttribution?.available
                  ? `已匹配 ${detail.alpharsixAttribution.matchedTrades} 笔 (${detail.alpharsixAttribution.sourceTimeframe})`
                  : '当前时间段无平台历史行情快照' }}
              </el-tag>
            </div>
          </template>
          <el-table :data="alpharsixAttributionRows" size="small" stripe empty-text="同步或回测该时间段行情数据后可自动展示五态盈亏归因">
            <el-table-column prop="label" label="行情状态" width="115" />
            <el-table-column prop="trades" label="交易数" width="75" align="right" />
            <el-table-column label="胜率" width="80" align="right">
              <template #default="{ row }"><span class="mono">{{ row.winRatePct }}%</span></template>
            </el-table-column>
            <el-table-column label="PF" width="75" align="right">
              <template #default="{ row }"><span class="mono">{{ row.profitFactor }}</span></template>
            </el-table-column>
            <el-table-column label="净盈亏" align="right">
              <template #default="{ row }">
                <b class="mono" :class="row.netProfit >= 0 ? 'pos' : 'neg'">{{ fmtUsd(row.netProfit) }}</b>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <el-card shadow="never">
          <template #header>
            <span class="card-hdr-title">多空绩效对比与 .set 参数快照</span>
          </template>
          <div class="ls-grid mono">
            <div class="ls-box">
              <div class="muted">多头 BUY ({{ detail.diagnostics?.longTrades || 0 }} 笔)</div>
              <div>胜率 <b>{{ detail.diagnostics?.longWinRatePct || 0 }}%</b> · PF <b>{{ detail.diagnostics?.longProfitFactor || 0 }}</b></div>
              <div :class="(detail.diagnostics?.longNetProfit || 0) >= 0 ? 'pos' : 'neg'">
                净利 {{ fmtUsd(detail.diagnostics?.longNetProfit) }}
              </div>
            </div>
            <div class="ls-box">
              <div class="muted">空头 SELL ({{ detail.diagnostics?.shortTrades || 0 }} 笔)</div>
              <div>胜率 <b>{{ detail.diagnostics?.shortWinRatePct || 0 }}%</b> · PF <b>{{ detail.diagnostics?.shortProfitFactor || 0 }}</b></div>
              <div :class="(detail.diagnostics?.shortNetProfit || 0) >= 0 ? 'pos' : 'neg'">
                净利 {{ fmtUsd(detail.diagnostics?.shortNetProfit) }}
              </div>
            </div>
          </div>

          <el-table :data="detail.parameters || []" size="small" max-height="190" style="margin-top: 10px" empty-text="未附带 .set 参数">
            <el-table-column prop="name" label="参数名" min-width="150"><template #default="{ row }"><code class="mono">{{ row.name }}</code></template></el-table-column>
            <el-table-column prop="value" label="值" width="110"><template #default="{ row }"><b class="mono">{{ row.value }}</b></template></el-table-column>
            <el-table-column label="优化区间" width="140">
              <template #default="{ row }">
                <span v-if="row.start || row.stop" class="mono">{{ row.start }} ~ {{ row.stop }} ({{ row.step }})</span>
                <span v-else class="muted">--</span>
              </template>
            </el-table-column>
          </el-table>
        </el-card>
      </div>

      <el-card shadow="never">
        <template #header>
          <div class="card-hdr">
            <span class="card-hdr-title">逐笔成交明细（共 {{ tradesPage.total }} 笔）</span>
            <div class="hdr-actions">
              <el-select v-model="tradesFilter.side" size="small" style="width: 100px" @change="$emit('load-trades', 1)">
                <el-option label="多空全部" value="ALL" />
                <el-option label="仅多单" value="BUY" />
                <el-option label="仅空单" value="SELL" />
              </el-select>
              <el-select v-model="tradesFilter.outcome" size="small" style="width: 100px" @change="$emit('load-trades', 1)">
                <el-option label="盈亏全部" value="ALL" />
                <el-option label="仅盈利" value="WIN" />
                <el-option label="仅亏损" value="LOSS" />
              </el-select>
            </div>
          </div>
        </template>

        <el-table :data="tradesPage.items" size="small" stripe>
          <el-table-column prop="ticket" label="订单号" width="95" />
          <el-table-column label="方向" width="72">
            <template #default="{ row }">
              <el-tag size="small" :type="row.side === 'BUY' ? 'success' : 'danger'" effect="plain">{{ row.side }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="volume" label="手数" width="70" align="right" />
          <el-table-column label="开仓时间 (UTC)" width="155"><template #default="{ row }"><span class="mono">{{ formatUtc(row.openTimeUtcMs) }}</span></template></el-table-column>
          <el-table-column label="平仓时间 (UTC)" width="155"><template #default="{ row }"><span class="mono">{{ formatUtc(row.closeTimeUtcMs) }}</span></template></el-table-column>
          <el-table-column label="开/平价" width="155"><template #default="{ row }"><span class="mono">{{ row.openPrice }} → {{ row.closePrice }}</span></template></el-table-column>
          <el-table-column label="净盈亏" width="105" align="right">
            <template #default="{ row }"><b class="mono" :class="row.netProfit >= 0 ? 'pos' : 'neg'">{{ fmtUsd(row.netProfit) }}</b></template>
          </el-table-column>
          <el-table-column label="结余" width="105" align="right"><template #default="{ row }"><span class="mono">{{ fmtUsd(row.balanceAfter) }}</span></template></el-table-column>
          <el-table-column prop="comment" label="备注" min-width="110" />
        </el-table>

        <div class="pager-wrap">
          <el-pagination
            small
            background
            layout="prev, pager, next, total"
            :current-page="tradesPage.page"
            :page-size="tradesPage.pageSize"
            :total="tradesPage.total"
            @current-change="(p: number) => $emit('load-trades', p)"
          />
        </div>
      </el-card>
    </div>

    <!-- MODE B: AI DIAGNOSIS & ACTIONABLE SUGGESTIONS -->
    <div v-else class="detail-stack">
      <el-card shadow="never">
        <div class="ai-control-bar">
          <div class="ai-ctrl-left">
            <b>当前存档：</b>{{ detail.summary.name }}
            <span class="mono muted">({{ detail.summary.symbol }} {{ detail.summary.timeframe }})</span>
          </div>
          <div class="ai-ctrl-right">
            <el-select v-model="aiReq.modelId" size="small" clearable placeholder="遵循 AI 场景路由" style="width: 210px">
              <el-option label="默认（遵循 AI 中心路由）" value="" />
              <el-option v-for="m in aiModels" :key="m.id" :label="`${m.name} (${m.modelName})`" :value="m.id" />
            </el-select>
            <el-input
              v-model="aiReq.customFocus"
              size="small"
              clearable
              placeholder="可选聚焦方向：如 压低最大回撤 / 排查美盘假突破"
              style="width: 260px"
            />
            <el-button size="small" type="primary" :loading="runningAi" @click="$emit('trigger-ai', false)">
              立即 AI 诊断
            </el-button>
            <el-button size="small" :loading="runningAi" @click="$emit('trigger-ai', true)">
              强制重跑
            </el-button>
          </div>
        </div>
      </el-card>

      <el-empty v-if="!activeAiReview" description="该存档尚未生成 AI 诊断建议，点击右上角「立即 AI 诊断」开始分析">
        <el-button type="primary" :loading="runningAi" @click="$emit('trigger-ai', false)">开始 AI 深度诊断</el-button>
      </el-empty>

      <template v-else>
        <el-card shadow="never">
          <div class="verdict-hdr">
            <div class="verdict-badges">
              <el-tag size="large" effect="dark" :type="gradeTagType(activeAiReview.review.overallGrade)">
                综合评级 {{ activeAiReview.review.overallGrade }}
              </el-tag>
              <el-tag :type="activeAiReview.review.overfittingRisk === 'LOW' ? 'success' : activeAiReview.review.overfittingRisk === 'HIGH' ? 'danger' : 'warning'">
                过拟合风险: {{ activeAiReview.review.overfittingRisk }}
              </el-tag>
              <el-tag :type="activeAiReview.review.liveReadiness === 'READY' ? 'success' : activeAiReview.review.liveReadiness === 'NOT_RECOMMENDED' ? 'danger' : 'warning'">
                实盘就绪度: {{ activeAiReview.review.liveReadiness }}
              </el-tag>
              <span class="mono muted">
                模型: {{ activeAiReview.provider }} / {{ activeAiReview.model }} ({{ activeAiReview.modeUsed }} · {{ activeAiReview.latencyMs }}ms{{ activeAiReview.fromCache ? ' · 缓存命中' : '' }})
              </span>
            </div>

            <el-select
              v-if="(detail.aiReviews || []).length > 1"
              :model-value="selectedReviewIdx"
              size="small"
              style="width: 210px"
              @update:model-value="(v: number) => $emit('update:selectedReviewIdx', v)"
            >
              <el-option
                v-for="(rv, idx) in detail.aiReviews"
                :key="rv.reviewId"
                :value="idx"
                :label="`#${idx + 1} · 评级 ${rv.review.overallGrade} · ${formatBjt(rv.createdAtUtcMs)}`"
              />
            </el-select>
          </div>

          <p class="exec-summary">{{ activeAiReview.review.executiveSummaryCn }}</p>

          <div class="two-col">
            <div class="list-box good">
              <div class="list-title">策略核心优势</div>
              <ul>
                <li v-for="(s, i) in activeAiReview.review.strengths" :key="i">{{ s }}</li>
              </ul>
            </div>
            <div class="list-box warn">
              <div class="list-title">核心短板与风险源头</div>
              <ul>
                <li v-for="(w, i) in activeAiReview.review.weaknesses" :key="i">{{ w }}</li>
              </ul>
            </div>
          </div>
        </el-card>

        <el-card shadow="never">
          <template #header>
            <div class="card-hdr">
              <span class="card-hdr-title">可执行参数修改建议（勾选后可一键生成新 .set 并复跑验证）</span>
              <div class="hdr-actions">
                <el-button size="small" type="primary" @click="$emit('apply-ai-params', true)">
                  采纳选中并回填复跑
                </el-button>
                <el-button size="small" @click="$emit('apply-ai-params', false)">
                  下载修改后 .set
                </el-button>
              </div>
            </div>
          </template>

          <el-table
            :data="activeAiReview.review.parameterSuggestions || []"
            size="small"
            stripe
            @selection-change="(rows: Mt5BacktestAiParamSuggestion[]) => $emit('update:selectedAiParamNames', rows.map((r) => r.paramName))"
          >
            <el-table-column type="selection" width="42" />
            <el-table-column label="优先级" width="76" align="center">
              <template #default="{ row }">
                <el-tag size="small" effect="dark" :type="row.priority === 'P0' ? 'danger' : row.priority === 'P1' ? 'warning' : 'info'">
                  {{ row.priority }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="paramName" label="参数名" width="180">
              <template #default="{ row }"><code class="mono">{{ row.paramName }}</code></template>
            </el-table-column>
            <el-table-column label="当前 → 建议值" width="160">
              <template #default="{ row }">
                <span class="mono muted">{{ row.currentValue }}</span> → <b class="mono pos">{{ row.suggestedValue }}</b>
              </template>
            </el-table-column>
            <el-table-column prop="suggestedOptRange" label="建议优化区间" width="165">
              <template #default="{ row }"><span class="mono">{{ row.suggestedOptRange }}</span></template>
            </el-table-column>
            <el-table-column prop="expectedImpact" label="预期改善" min-width="190" />
            <el-table-column prop="rationaleCn" label="量化依据" min-width="230" />
          </el-table>
        </el-card>

        <div class="two-col">
          <el-card v-if="activeAiReview.review.alpharsixFilterSuggestion" shadow="never">
            <template #header>
              <div class="card-hdr">
                <span class="card-hdr-title">行情护盾联动建议（同步至 /mt5-trading）</span>
                <el-tag size="small" type="success">AUTO_ALPHARSIX</el-tag>
              </div>
            </template>
            <div class="shield-box">
              <div><b>建议观察周期：</b><code class="mono">{{ activeAiReview.review.alpharsixFilterSuggestion.recommendedTimeframe }}</code></div>
              <div>
                <b>建议允许行情：</b>
                <el-tag
                  v-for="r in activeAiReview.review.alpharsixFilterSuggestion.recommendedAllowedAlpharsixs"
                  :key="r"
                  size="small"
                  style="margin-right: 4px"
                >
                  {{ ALPHARSIX_CN[r] || r }}
                </el-tag>
              </div>
              <div><b>MICRO HALT 自动只平不开：</b>{{ activeAiReview.review.alpharsixFilterSuggestion.enableHaltAutoPause ? '强烈建议开启' : '可选' }}</div>
              <div><b>建议单策略日亏红线：</b><b class="mono">${{ activeAiReview.review.alpharsixFilterSuggestion.recommendedDailyLossUsd }}</b></div>
              <p class="muted">{{ activeAiReview.review.alpharsixFilterSuggestion.rationaleCn }}</p>

              <div class="shield-sync-row">
                <el-select
                  :model-value="shieldSyncStrategyId"
                  size="small"
                  placeholder="选择要同步的实盘策略"
                  style="width: 230px"
                  @update:model-value="(v: string) => $emit('update:shieldSyncStrategyId', v)"
                >
                  <el-option
                    v-for="s in mt5LiveStrategies"
                    :key="s.strategyId"
                    :label="`${s.name} (Magic ${s.magicNumber})`"
                    :value="s.strategyId"
                  />
                </el-select>
                <el-checkbox
                  :model-value="shieldSwitchToAuto"
                  @update:model-value="(v: string | number | boolean) => $emit('update:shieldSwitchToAuto', Boolean(v))"
                >
                  同时切换为 AUTO_ALPHARSIX
                </el-checkbox>
                <el-button size="small" type="primary" :loading="syncingShield" @click="$emit('sync-shield')">
                  一键同步护盾配置
                </el-button>
              </div>
            </div>
          </el-card>

          <el-card shadow="never">
            <template #header><span class="card-hdr-title">风控纪律、MQL5 代码改造与下一步实验计划</span></template>
            <div class="advice-block">
              <div class="sub-t">风控改进建议</div>
              <ul>
                <li v-for="(x, i) in activeAiReview.review.riskControlSuggestions" :key="i">{{ x }}</li>
              </ul>
              <div class="sub-t">策略逻辑 / MQL5 代码建议</div>
              <ul>
                <li v-for="(x, i) in activeAiReview.review.codeLogicSuggestions" :key="i">{{ x }}</li>
              </ul>
              <div class="sub-t">下一步验证路线</div>
              <p class="next-plan">{{ activeAiReview.review.nextExperimentPlanCn }}</p>
            </div>
          </el-card>
        </div>
      </template>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed } from 'vue';
import { ALPHARSIX_CN, formatBjt, formatUtc } from '@/api/client';
import Mt5BacktestReportCharts from '@/components/mt5-backtest/Mt5BacktestReportCharts.vue';
import type {
  Mt5BacktestAiParamSuggestion,
  Mt5BacktestArchiveDetail,
  Mt5BacktestTradesPage,
} from '@/composables/useMt5BacktestArchives';
import type { Mt5StrategyItem } from '@/types/alpharsix';

interface AiModelOption {
  id: string;
  name: string;
  modelName?: string;
}

const props = defineProps<{
  visible: boolean;
  mode: 'report' | 'ai';
  detail: Mt5BacktestArchiveDetail | null;
  tradesPage: Mt5BacktestTradesPage;
  tradesFilter: { side: string; outcome: string };
  aiModels: AiModelOption[];
  aiReq: { modelId: string; customFocus: string };
  runningAi: boolean;
  selectedReviewIdx: number;
  mt5LiveStrategies: Mt5StrategyItem[];
  shieldSyncStrategyId: string;
  shieldSwitchToAuto: boolean;
  syncingShield: boolean;
}>();

defineEmits<{
  (e: 'update:visible', v: boolean): void;
  (e: 'update:mode', v: 'report' | 'ai'): void;
  (e: 'update:selectedReviewIdx', v: number): void;
  (e: 'update:selectedAiParamNames', v: string[]): void;
  (e: 'update:shieldSyncStrategyId', v: string): void;
  (e: 'update:shieldSwitchToAuto', v: boolean): void;
  (e: 'clone-runner'): void;
  (e: 'export-zip', archiveId: string): void;
  (e: 'load-trades', page: number): void;
  (e: 'trigger-ai', forceRefresh: boolean): void;
  (e: 'apply-ai-params', fillRunner: boolean): void;
  (e: 'sync-shield'): void;
}>();

const activeAiReview = computed(() => {
  const list = props.detail?.aiReviews || [];
  return list[props.selectedReviewIdx] || list[0] || null;
});

const alpharsixAttributionRows = computed(() => {
  const byReg = props.detail?.alpharsixAttribution?.byAlpharsix || {};
  return Object.values(byReg);
});

function fmtUsd(v: number | string | null | undefined): string {
  const n = Number(v || 0);
  return `${n >= 0 ? '+' : '-'}$${Math.abs(n).toFixed(2)}`;
}

function gradeTagType(g: string): 'success' | 'warning' | 'danger' {
  if (g === 'A' || g === 'B') return 'success';
  if (g === 'C') return 'warning';
  return 'danger';
}
</script>

<style scoped>
.drawer-hdr-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  width: 100%;
  padding-right: 12px;
}
.drawer-hdr-left { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.drawer-hdr-title { font-size: 15px; font-weight: 700; color: var(--text-primary); }
.detail-stack { display: flex; flex-direction: column; gap: 14px; }
.detail-banner {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 14px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
}
.detail-meta { font-size: 12px; color: var(--text-secondary); }
.hdr-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.kpi-card {
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  border-radius: 10px;
  padding: 11px 13px;
}
.kpi-lbl { font-size: 11.5px; color: var(--text-secondary); }
.kpi-val { font-size: 18px; font-weight: 700; margin-top: 4px; }
.kpi-sub { font-size: 11px; color: var(--text-tertiary); margin-top: 3px; }
.pos { color: var(--apple-green); }
.neg { color: var(--apple-red); }
.muted { color: var(--text-tertiary); font-size: 12px; }
.two-col { display: grid; grid-template-columns: repeat(auto-fit, minmax(380px, 1fr)); gap: 12px; }
.ls-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.ls-box {
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--bg-subtle);
  border: 1px solid var(--border-hairline);
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12.5px;
}
.pager-wrap { display: flex; justify-content: flex-end; margin-top: 10px; }
.ai-control-bar { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; }
.ai-ctrl-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.verdict-hdr { display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 10px; }
.verdict-badges { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.exec-summary { font-size: 13px; line-height: 1.65; color: var(--text-primary); margin: 0 0 12px; }
.list-box { padding: 12px 14px; border-radius: 10px; background: var(--bg-subtle); border: 1px solid var(--border-hairline); }
.list-box.good { border-left: 3px solid var(--apple-green); }
.list-box.warn { border-left: 3px solid var(--apple-orange); }
.list-title { font-size: 12.5px; font-weight: 700; margin-bottom: 6px; }
.list-box ul { margin: 0; padding-left: 18px; font-size: 12.5px; line-height: 1.6; color: var(--text-secondary); }
.shield-box { display: flex; flex-direction: column; gap: 8px; font-size: 12.5px; }
.shield-sync-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 4px; }
.advice-block { font-size: 12.5px; line-height: 1.6; color: var(--text-secondary); }
.advice-block ul { margin: 4px 0 10px; padding-left: 18px; }
.sub-t { font-weight: 700; color: var(--text-primary); margin-top: 6px; }
.next-plan { margin: 4px 0 0; color: var(--text-primary); }
</style>
