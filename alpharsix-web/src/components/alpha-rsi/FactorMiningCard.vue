<template>
  <el-card shadow="never" class="mining-card">
    <template #header>
      <div class="card-hdr">
        <span>全因子挖掘引擎（等频分位 · 多空分向 Rank IC · BH-FDR 多重检验 · 1D/2D 规则扫描）</span>
        <div class="hdr-right">
          <el-tag
            v-if="result"
            size="small"
            :type="result.computed_by === 'java-degraded-offline' ? 'warning' : 'success'"
            effect="plain"
          >
            {{ result.computed_by === 'java-degraded-offline' ? 'AI Harness 离线降级' : `扫描 ${result.factors_scanned} 因子 · FDR显著 ${result.fdr_significant_count}` }}
          </el-tag>
          <el-button size="small" type="primary" plain :loading="loading" @click="$emit('run')">
            运行全因子扫描
          </el-button>
        </div>
      </div>
    </template>

    <el-alert
      v-if="result?.warning"
      :title="result.warning"
      type="warning"
      show-icon
      :closable="false"
      style="margin-bottom: 10px"
    />

    <div v-if="!result" class="empty-hint">
      点击右上角「运行全因子扫描」，自动对全部 23 个内置无量纲因子及扩展因子（<code>extra_features_json</code>）执行 BH-FDR 显著性筛选、正交去冗余与 1D/区间/2D 交互规则挖掘（含 Purge 隔断，物理隔离 HOLDOUT）。
    </div>

    <div v-else class="mining-body">
      <div class="mining-summary">
        <span>样本 n={{ result.executed_count }}</span>
        <span>基线期望 {{ fmtSigned(result.baseline_expectancy_r, 3) }}R</span>
        <span>扩展因子 {{ result.extra_factors_scanned ?? 0 }} 个</span>
        <span v-if="(result.purged_overlap_count ?? 0) > 0">
          Purge 隔断剔除 {{ result.purged_overlap_count }} 笔
        </span>
        <span v-if="result.shadow_filter_net_value_add_r != null">
          影子过滤净增 {{ fmtSigned(result.shadow_filter_net_value_add_r, 2) }}R
        </span>
      </div>

      <el-table
        v-if="result.ranked_factors?.length"
        :data="result.ranked_factors.slice(0, 12)"
        size="small"
        stripe
      >
        <el-table-column label="无量纲因子" min-width="170">
          <template #default="{ row }">
            <span class="mono">{{ row.factor }}</span>
            <el-tag v-if="row.source === 'EXTRA_JSON'" size="small" type="info" effect="plain" style="margin-left: 6px">
              扩展
            </el-tag>
            <el-tag v-if="row.directional_asymmetry" size="small" type="warning" effect="plain" style="margin-left: 4px">
              多空不对称
            </el-tag>
            <el-tag
              v-if="row.orthogonal_selected === false && row.redundant_with"
              size="small"
              type="info"
              effect="plain"
              style="margin-left: 4px"
            >
              与 {{ row.redundant_with }} 冗余
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="Rank IC" width="90">
          <template #default="{ row }">
            <span class="mono">{{ fmtSigned(row.rank_ic, 3) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="BUY / SELL IC" width="140">
          <template #default="{ row }">
            <span class="mono">
              {{ row.buy_rank_ic != null ? fmtSigned(row.buy_rank_ic, 2) : '--' }}
              /
              {{ row.sell_rank_ic != null ? fmtSigned(row.sell_rank_ic, 2) : '--' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="分位差 (R)" width="96">
          <template #default="{ row }">
            <span class="mono">{{ fmtSigned(row.top_bottom_spread_r, 3) }}R</span>
          </template>
        </el-table-column>
        <el-table-column label="单调性" width="84">
          <template #default="{ row }">
            <span class="mono">{{ fmtSigned(row.monotonicity_score, 2) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="FDR q值" width="90">
          <template #default="{ row }">
            <span class="mono">{{ row.q_value.toFixed(3) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="显著性" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.fdr_significant ? 'success' : 'info'" effect="plain">
              {{ row.fdr_significant ? 'FDR 显著' : '观察' }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="result.mined_rules?.length" class="rules-section">
        <div class="rules-title">挖掘出的 L2 可编译 1D/2D 过滤规则候选</div>
        <div class="rules-grid">
          <div v-for="rule in result.mined_rules" :key="rule.rule_id" class="rule-item">
            <div class="rule-hdr">
              <div class="rule-tags">
                <el-tag size="small" type="danger" effect="plain">{{ rule.action }} · {{ rule.direction }}</el-tag>
                <el-tag v-if="rule.rule_kind === '1D_BAND'" size="small" type="info" effect="plain">
                  区间止血
                </el-tag>
                <el-tag v-if="rule.fdr_significant" size="small" type="success" effect="plain">
                  FDR显著
                </el-tag>
                <el-tag
                  v-if="rule.confirm_value_add_r != null"
                  size="small"
                  :type="rule.confirm_passed ? 'success' : 'warning'"
                  effect="plain"
                >
                  {{ rule.confirm_passed ? '双折确认' : 'Confirm衰减' }}
                </el-tag>
              </div>
              <span class="mono rule-metric">
                净救回 {{ fmtSigned(rule.net_value_add_r, 2) }}R · 期望增益 {{ fmtSigned(rule.expectancy_gain_r, 3) }}R · {{ rule.q_value != null ? `q=${rule.q_value.toFixed(3)}` : `p=${rule.p_value.toFixed(3)}` }}
              </span>
            </div>
            <div class="rule-expr mono">
              {{ formatConditions(rule) }}
            </div>
            <div class="rule-footer">
              <span v-if="rule.rationale" class="rule-note">{{ rule.rationale }}</span>
              <el-button
                v-if="rule.l2_compilable !== false"
                size="small"
                type="primary"
                link
                :disabled="!canLaunch"
                @click="$emit('launch-rule', rule)"
              >
                以此规则发起 L2 战役
              </el-button>
            </div>
          </div>
        </div>
      </div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import type { FactorMiningResponse, MinedRuleCandidate } from '@/types/alphaRsi';

defineProps<{
  result: FactorMiningResponse | null;
  loading: boolean;
  canLaunch?: boolean;
}>();

defineEmits<{
  (e: 'run'): void;
  (e: 'launch-rule', rule: MinedRuleCandidate): void;
}>();

function fmtSigned(v: number | null | undefined, digits: number): string {
  if (v == null || Number.isNaN(v)) return '--';
  return `${v >= 0 ? '+' : ''}${v.toFixed(digits)}`;
}

function formatConditions(rule: MinedRuleCandidate): string {
  return (rule.conditions || [])
    .map((c) => `${c.abs_value ? `|${c.feature}|` : c.feature} ${c.op} ${c.threshold}`)
    .join(' AND ');
}
</script>

<style scoped>
.hdr-right {
  display: flex;
  align-items: center;
  gap: 8px;
}
.empty-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.6;
}
.mining-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.mining-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.rules-title {
  font-size: 12px;
  font-weight: 600;
  margin-bottom: 8px;
}
.rules-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
  gap: 8px;
}
.rule-item {
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-lighter);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.rule-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  flex-wrap: wrap;
}
.rule-tags {
  display: flex;
  align-items: center;
  gap: 4px;
}
.rule-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.rule-metric {
  font-size: 11px;
  color: var(--el-color-success);
}
.rule-expr {
  font-size: 12px;
  font-weight: 600;
}
.rule-note {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
</style>
