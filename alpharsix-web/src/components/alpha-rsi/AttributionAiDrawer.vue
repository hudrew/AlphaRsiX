<template>
  <el-drawer
    :model-value="visible"
    title="AI 只读归因诊断报告"
    size="520px"
    @close="$emit('update:visible', false)"
  >
    <div v-if="!diagnosis" class="empty-tip">暂无诊断记录。</div>
    <div v-else class="diag-body">
      <div class="diag-meta">
        <el-tag size="small" type="primary" effect="plain">{{ diagnosis.symbol }}</el-tag>
        <el-tag size="small" type="info" effect="plain">
          {{ diagnosis.provider }} / {{ diagnosis.model }}
        </el-tag>
        <el-tag size="small" effect="plain">n={{ diagnosis.sampleCount }}</el-tag>
        <el-tag size="small" effect="plain">{{ diagnosis.latencyMs }} ms</el-tag>
      </div>

      <div class="hash-line mono">
        输入统计摘要 SHA-256: {{ diagnosis.inputStatsSha256.slice(0, 20) }}...
      </div>

      <el-card shadow="never" class="diag-section">
        <template #header><div class="card-hdr">Top 盈利优势区间</div></template>
        <ul class="diag-list">
          <li v-for="(item, idx) in diagnosis.findings.top_edge_zones || []" :key="idx">{{ item }}</li>
        </ul>
      </el-card>

      <el-card shadow="never" class="diag-section">
        <template #header><div class="card-hdr">Top 失血黑洞区间</div></template>
        <ul class="diag-list">
          <li v-for="(item, idx) in diagnosis.findings.top_bleed_zones || []" :key="idx">{{ item }}</li>
        </ul>
      </el-card>

      <el-card shadow="never" class="diag-section">
        <template #header><div class="card-hdr">实盘 vs 回测滑点偏差</div></template>
        <p class="diag-text">{{ diagnosis.findings.live_backtest_drift || '--' }}</p>
      </el-card>

      <el-card shadow="never" class="diag-section">
        <template #header><div class="card-hdr">可证伪改进假设草案（只读，不自动改代码）</div></template>
        <div v-if="!diagnosis.hypotheses?.length" class="diag-text">暂无满足显著性门槛的假设建议。</div>
        <div v-for="(hyp, idx) in diagnosis.hypotheses" :key="idx" class="hyp-card">
          <div class="hyp-title">
            <span>{{ hyp.title }}</span>
            <el-tag size="small" type="warning" effect="plain">{{ hyp.target_slot }}</el-tag>
          </div>
          <div class="hyp-row"><b>依据：</b>{{ hyp.evidence_summary }}</div>
          <div class="hyp-row"><b>建议：</b>{{ hyp.proposed_change }}</div>
          <div class="hyp-row"><b>证伪标准：</b>{{ hyp.falsification_criteria }}</div>
          <div class="hyp-actions">
            <el-button
              size="small"
              type="primary"
              plain
              :disabled="!alphaStore.isAdmin"
              @click="launchFromHypothesis(hyp)"
            >
              以此假设发起进化
            </el-button>
          </div>
        </div>
      </el-card>

      <el-alert
        v-for="(c, idx) in diagnosis.findings.cautions || []"
        :key="idx"
        :title="c"
        type="info"
        :closable="false"
        show-icon
        style="margin-top: 8px;"
      />
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';
import type { DiagnosisHypothesis, DiagnosisRecord, SeedCampaignDraft } from '@/types/alphaRsi';

const alphaStore = useAlphaRsiStore();

const props = defineProps<{
  visible: boolean;
  diagnosis: DiagnosisRecord | null;
  profileId?: string;
  strategyVersionId?: string;
  timeframe?: string;
  eaParamNames?: string[];
}>();

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void;
  (e: 'launch-evolution', draft: SeedCampaignDraft): void;
}>();

function launchFromHypothesis(hyp: DiagnosisHypothesis): void {
  if (!props.diagnosis) return;
  const level = hyp.target_slot === 'L2_DSL' || hyp.target_slot === 'L3_SLOT_CODE'
    ? hyp.target_slot
    : 'L1_SET';
  const corpus = `${hyp.title} ${hyp.rationale} ${hyp.proposed_change}`.toLowerCase();
  const matchedParams = (props.eaParamNames || []).filter((p) => corpus.includes(p.toLowerCase()));
  emit('launch-evolution', {
    diagnosisId: props.diagnosis.diagnosisId,
    campaignName: `${props.diagnosis.symbol} · ${hyp.title}`.slice(0, 80),
    evolutionLevel: level,
    symbol: props.diagnosis.symbol,
    profileId: props.profileId || props.diagnosis.profileId || undefined,
    strategyVersionId: props.strategyVersionId || undefined,
    timeframe: props.timeframe || undefined,
    targetParamKeys: matchedParams.length > 0 ? matchedParams : undefined,
    researchPrompt: hyp.rationale,
    proposedChangeSummary: hyp.proposed_change
  });
  emit('update:visible', false);
}
</script>

<style scoped>
.diag-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.diag-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.hash-line {
  font-size: 11px;
  color: var(--text-tertiary);
}
.diag-section :deep(.el-card__body) {
  padding: 12px 14px;
}
.diag-list {
  margin: 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.6;
}
.diag-text {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
}
.hyp-card {
  border: 1px solid var(--border-hairline);
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 8px;
}
.hyp-title {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-weight: 600;
  font-size: 13px;
  margin-bottom: 6px;
}
.hyp-row {
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.5;
}
.hyp-actions {
  margin-top: 8px;
  display: flex;
  justify-content: flex-end;
}
.empty-tip {
  color: var(--text-tertiary);
  padding: 24px 0;
  text-align: center;
}
</style>
