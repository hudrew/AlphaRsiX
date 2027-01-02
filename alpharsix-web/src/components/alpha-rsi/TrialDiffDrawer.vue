<template>
  <el-drawer
    :model-value="visible"
    title="试错账本详情 · 参数 Diff 与裁判门体检"
    size="580px"
    @close="$emit('update:visible', false)"
  >
    <div v-if="!trial" class="empty-tip">请选择一条试错记录。</div>
    <div v-else class="drawer-body">
      <div class="meta-tags">
        <el-tag size="small" :type="trial.finalVerdict === 'PASSED' ? 'success' : 'danger'">
          {{ trial.finalVerdict }}
        </el-tag>
        <el-tag size="small" effect="plain">Gen {{ trial.generation }} · #{{ trial.trialSeqNo }}</el-tag>
        <el-tag size="small" type="info" effect="plain">{{ trial.mutationType }}</el-tag>
        <el-tag v-if="trial.parentTrialId" size="small" effect="plain">
          父本: {{ trial.parentTrialId }}
        </el-tag>
        <el-tag v-if="trial.slotRelPath" size="small" type="info" effect="plain">
          {{ trial.slotRelPath }}
        </el-tag>
        <el-tag v-if="trial.mt5JobId" size="small" type="success" effect="plain">
          MT5 Job: {{ trial.mt5JobId }}
        </el-tag>
        <el-tag v-else-if="isCacheHit" size="small" type="info" effect="plain">
          实验指纹缓存复用（非新增独立样本）
        </el-tag>
        <el-tag v-else size="small" type="warning" effect="plain">无独立 Tester 证据</el-tag>
      </div>

      <div class="hash-row mono">
        制品 SHA-256: {{ trial.artifactSha256?.slice(0, 24) || '--' }}...
        · Fitness: {{ trial.fitnessScore != null ? trial.fitnessScore.toFixed(4) : '--' }}
        <span v-if="rawFitnessScore != null"> · Raw: {{ rawFitnessScore.toFixed(4) }}</span>
        · Deflated: {{ trial.deflatedPenalty != null ? trial.deflatedPenalty.toFixed(4) : '--' }}
        <span v-if="trial.durationMs"> · 耗时: {{ trial.durationMs >= 1000 ? `${(trial.durationMs / 1000).toFixed(1)}s` : `${trial.durationMs}ms` }}</span>
      </div>

      <el-alert
        v-if="snapshotCsvMissing"
        type="warning"
        show-icon
        :closable="false"
        title="未采集到逐笔 FeatureSnapshot CSV，部分统计门禁已降级跳过"
        :description="skippedChecksText"
      />

      <div v-if="baselineDeltaTags.length" class="meta-tags">
        <el-tag
          v-for="item in baselineDeltaTags"
          :key="item.label"
          size="small"
          :type="item.positive ? 'success' : 'danger'"
          effect="plain"
          class="mono"
        >
          {{ item.label }}: {{ item.value }}
        </el-tag>
      </div>

      <el-card shadow="never" class="sec-card">
        <template #header><div class="sec-hdr">假设与红队 / 静态安检审计</div></template>
        <div class="audit-meta">
          <div>
            <b>Critic 审校：</b>
            <el-tag size="small" :type="trial.criticVerdict === 'APPROVED' ? 'success' : 'warning'" effect="plain">
              {{ trial.criticVerdict }}
            </el-tag>
            <span class="audit-note">{{ trial.criticReason || '--' }}</span>
          </div>
          <div>
            <b>静态安检：</b>
            <el-tag size="small" :type="trial.guardrailPassed ? 'success' : 'danger'" effect="plain">
              {{ trial.guardrailPassed ? 'PASS' : 'REJECTED' }}
            </el-tag>
            <span v-if="guardrailViolations.length" class="audit-note">
              违规项: {{ guardrailViolations.join(', ') }}
            </span>
          </div>
          <div v-if="hypothesisEntries.length" class="hyp-kv">
            <div v-for="item in hypothesisEntries" :key="item.key" class="hyp-kv-row">
              <b>{{ item.key }}：</b><span>{{ item.value }}</span>
            </div>
          </div>
        </div>
      </el-card>

      <el-card shadow="never" class="sec-card">
        <template #header><div class="sec-hdr">IS / OOS / Stress / Plateau 四组实测明细</div></template>
        <el-table :data="stageMetricsRows" size="small" stripe>
          <el-table-column prop="stage" label="评估阶段" width="110" />
          <el-table-column prop="summary" label="关键指标" min-width="260" />
        </el-table>
      </el-card>

      <el-card v-if="stageTimingEntries.length" shadow="never" class="sec-card">
        <template #header><div class="sec-hdr">P2 阶段耗时分解（Profiling）</div></template>
        <div class="meta-tags">
          <el-tag
            v-for="item in stageTimingEntries"
            :key="item.label"
            size="small"
            type="info"
            effect="plain"
            class="mono"
          >
            {{ item.label }}: {{ item.value }}
          </el-tag>
        </div>
      </el-card>

      <el-card shadow="never" class="sec-card">
        <template #header><div class="sec-hdr">四道硬裁判门明细</div></template>
        <el-table v-if="gateChecks.length" :data="gateChecks" size="small" stripe>
          <el-table-column prop="gate" label="闸门" min-width="140" />
          <el-table-column label="状态" width="76">
            <template #default="{ row }">
              <el-tag size="small" :type="row.passed ? 'success' : 'danger'">
                {{ row.passed ? 'PASS' : 'FAIL' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="detail" label="实测 / 门槛" min-width="180" show-overflow-tooltip />
        </el-table>
        <div v-else class="empty-tip">{{ trial.rejectDetail || '暂无闸门明细。' }}</div>
      </el-card>

      <el-card shadow="never" class="sec-card">
        <template #header>
          <div class="sec-hdr">
            <span>蒙特卡洛 1,000 次路径重排体检</span>
            <el-button
              size="small"
              type="primary"
              plain
              :loading="mcLoading"
              :disabled="!hasRealOosReturns"
              @click="triggerMonteCarlo"
            >
              运行体检
            </el-button>
          </div>
        </template>
        <div v-if="mcResult" class="mc-grid">
          <div class="mc-box">
            <span class="mc-lbl">DD95 / DD99</span>
            <span class="mc-val mono">{{ mcResult.dd95Pct.toFixed(2) }}% / {{ mcResult.dd99Pct.toFixed(2) }}%</span>
          </div>
          <div class="mc-box">
            <span class="mc-lbl">触及日亏熔断概率</span>
            <span class="mc-val mono">{{ (mcResult.dailyLossBreachProb * 100).toFixed(1) }}%</span>
          </div>
          <div class="mc-box">
            <span class="mc-lbl">建议单笔风险上限</span>
            <span class="mc-val mono">{{ mcResult.recommendedRiskPerTradePct.toFixed(2) }}%</span>
          </div>
        </div>
        <div v-else-if="!hasRealOosReturns" class="empty-tip">
          该 Trial 缺少真实逐笔 OOS 收益序列（trade_returns_pct），严禁使用合成数据替代。
        </div>
        <div v-else class="empty-tip">点击“运行体检”基于真实 OOS 收益序列执行 1,000 次块状 Bootstrap 重排。</div>
      </el-card>

      <el-card shadow="never" class="sec-card">
        <template #header><div class="sec-hdr">参数 / 插槽 Diff</div></template>
        <div v-if="mutatedParamEntries.length" class="meta-tags" style="margin-bottom: 8px">
          <el-tag v-for="item in mutatedParamEntries" :key="item.key" size="small" type="primary" effect="plain" class="mono">
            {{ item.key }}={{ item.value }}
          </el-tag>
        </div>
        <pre class="diff-block mono">{{ trial.mutationDiffText || '(无 Diff 变更)' }}</pre>
      </el-card>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { runMonteCarlo } from '@/api/alphaRsi';
import type { MonteCarloResponse, TrialRecord } from '@/types/alphaRsi';

const props = defineProps<{
  visible: boolean;
  trial: TrialRecord | null;
}>();

defineEmits<{
  (e: 'update:visible', value: boolean): void;
}>();

const mcLoading = ref(false);
const mcResult = ref<MonteCarloResponse | null>(null);

watch(
  () => props.trial?.trialId,
  () => {
    mcResult.value = null;
  }
);

const gateChecks = computed(() => {
  const raw = props.trial?.gatesVerdict?.checks;
  return Array.isArray(raw) ? raw : [];
});

const guardrailViolations = computed<string[]>(() => {
  const raw = props.trial?.guardrailReport?.violations;
  if (!Array.isArray(raw)) return [];
  return raw.map((v) => (typeof v === 'string' ? v : String((v as Record<string, unknown>)?.rule_id ?? JSON.stringify(v))));
});

const isCacheHit = computed(() => Boolean((props.trial?.guardrailReport as Record<string, unknown> | undefined)?.cache_hit === true));

const rawFitnessScore = computed<number | null>(() => {
  const val = (props.trial?.gatesVerdict as Record<string, unknown> | undefined)?.raw_fitness_score;
  return typeof val === 'number' && Number.isFinite(val) ? val : null;
});

const snapshotCsvMissing = computed(() =>
  Boolean((props.trial?.guardrailReport as Record<string, unknown> | undefined)?.snapshot_csv_missing === true)
);

const skippedChecksText = computed(() => {
  const raw = (props.trial?.guardrailReport as Record<string, unknown> | undefined)?.skipped_checks;
  if (Array.isArray(raw) && raw.length > 0) {
    return `降级跳过项：${raw.map(String).join('、')}`;
  }
  return '建议核对宿主 EA 的 g_snap.Open("alpha_rsi_snapshots_" + _Symbol + ".csv", ...) 埋点。';
});

const baselineDeltaTags = computed(() => {
  const oos = (props.trial?.oosMetrics ?? {}) as Record<string, unknown>;
  const items: Array<{ label: string; value: string; positive: boolean }> = [];
  const pushNum = (key: string, label: string, suffix: string, digits: number) => {
    const v = oos[key];
    if (typeof v === 'number' && Number.isFinite(v)) {
      items.push({ label, value: `${v >= 0 ? '+' : ''}${v.toFixed(digits)}${suffix}`, positive: v > 0 });
    }
  };
  pushNum('oos_expectancy_r_delta', 'ΔExpR', 'R', 4);
  pushNum('oos_expectancy_delta', 'ΔExp(USD)', '', 2);
  pushNum('oos_pf_delta', 'ΔPF', '', 3);
  pushNum('oos_calmar_delta', 'ΔCalmar', '', 3);
  return items;
});

const stageTimingEntries = computed(() => {
  const gr = props.trial?.guardrailReport as Record<string, unknown> | undefined;
  const st = gr?.stage_timings_ms as Record<string, unknown> | undefined;
  if (!st || typeof st !== 'object') return [];
  const labelMap: Record<string, string> = {
    compileMs: 'MetaEditor 编译',
    coreCheckMs: 'Core 哈希校验',
    isBacktestMs: 'IS 回测',
    oosBacktestMs: 'OOS 回测',
    stressBacktestMs: '压力回测',
    plateauBacktestMs: '高原扰动',
    reportParseMs: '报告解析',
    causalCheckMs: '因果前缀检验',
    totalFunnelMs: '漏斗总耗时',
    totalJobMs: '任务总耗时',
    savedBacktestMs: '缓存节省耗时'
  };
  return Object.entries(st)
    .filter(([, v]) => typeof v === 'number' && Number.isFinite(v) && v > 0)
    .map(([k, v]) => {
      const ms = Number(v);
      return {
        label: labelMap[k] || k,
        value: ms >= 1000 ? `${(ms / 1000).toFixed(2)}s` : `${Math.round(ms)}ms`
      };
    });
});

const hypothesisEntries = computed(() => {
  const h = props.trial?.hypothesis;
  if (!h || typeof h !== 'object') return [];
  return Object.entries(h)
    .filter(([, v]) => v != null && String(v).trim() !== '')
    .map(([key, v]) => ({ key, value: typeof v === 'string' ? v : JSON.stringify(v) }));
});

const mutatedParamEntries = computed(() => {
  const m = props.trial?.mutatedParams;
  if (!m || typeof m !== 'object') return [];
  return Object.entries(m)
    .filter(([, v]) => v != null)
    .map(([key, v]) => ({ key, value: typeof v === 'number' ? Number(v.toFixed(4)) : String(v) }));
});

const stageMetricsRows = computed(() => {
  const t = props.trial;
  if (!t) return [];
  const fmt = (m?: Record<string, unknown>) => {
    if (!m || !Object.keys(m).length) return '--';
    return Object.entries(m)
      .filter(([k]) => k !== 'trade_returns_pct' && k !== 'tradeReturnsPct')
      .map(([k, v]) => `${k}=${typeof v === 'number' ? Number(v.toFixed(4)) : String(v)}`)
      .join(' · ');
  };
  return [
    { stage: 'IS 训练期', summary: fmt(t.isMetrics) },
    { stage: 'WFA OOS', summary: fmt(t.oosMetrics) },
    { stage: '滑点压力', summary: fmt(t.stressMetrics) },
    { stage: '参数高原', summary: fmt(t.plateauMetrics) }
  ];
});

const oosReturns = computed<number[]>(() => {
  const oosMap = props.trial?.oosMetrics || {};
  const rawReturns = oosMap.trade_returns_pct ?? oosMap.tradeReturnsPct;
  if (!Array.isArray(rawReturns)) return [];
  return rawReturns.map(Number).filter(Number.isFinite);
});

const hasRealOosReturns = computed(() => oosReturns.value.length > 0);

async function triggerMonteCarlo(): Promise<void> {
  if (!props.trial || !hasRealOosReturns.value) return;
  mcLoading.value = true;
  try {
    mcResult.value = await runMonteCarlo({
      oosTradeReturnsPct: oosReturns.value,
      iterations: 1000,
      blockSize: 5,
      missedFillProb: 0.05
    });
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : '蒙特卡洛体检失败');
  } finally {
    mcLoading.value = false;
  }
}
</script>

<style scoped>
.drawer-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.meta-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.hash-row {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.sec-hdr {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-weight: 600;
  font-size: 13px;
}
.mc-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
}
.mc-box {
  padding: 8px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.mc-lbl {
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
.mc-val {
  font-size: 13px;
  font-weight: 600;
}
.diff-block {
  margin: 0;
  padding: 10px;
  border-radius: 6px;
  background: var(--el-fill-color-darker);
  font-size: 12px;
  max-height: 220px;
  overflow: auto;
  white-space: pre-wrap;
}
.empty-tip {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  padding: 8px 0;
}
.mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.audit-meta {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12px;
}
.audit-note {
  margin-left: 8px;
  color: var(--el-text-color-secondary);
}
.hyp-kv {
  margin-top: 4px;
  padding: 6px 8px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.hyp-kv-row {
  word-break: break-word;
}
</style>
