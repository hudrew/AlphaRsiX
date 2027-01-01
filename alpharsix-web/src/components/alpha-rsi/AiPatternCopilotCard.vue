<template>
  <el-card shadow="never" class="ai-copilot-card">
    <template #header>
      <div class="card-hdr">
        <div class="hdr-left">
          <span>AI Agent 数据找规律与策略修改建议</span>
          <el-tag size="small" type="info" effect="plain">只读建议 · 绝不自动改实盘</el-tag>
          <el-tag v-if="boundProfile" size="small" type="primary" effect="plain">
            已绑定 {{ boundProfile.eaName }}（{{ boundParamNames.length }} 项可调参数）
          </el-tag>
        </div>
        <div class="hdr-actions">
          <el-radio-group v-model="mode" size="small">
            <el-radio-button value="AUTO">Agent 自动找规律</el-radio-button>
            <el-radio-button value="GUIDED">人工提示词协作</el-radio-button>
          </el-radio-group>
          <el-button
            v-if="latestDiagnosis"
            size="small"
            link
            type="primary"
            @click="emit('open-drawer', latestDiagnosis)"
          >
            打开完整诊断报告
          </el-button>
        </div>
      </div>
    </template>

    <div class="copilot-body">
      <div class="mode-intro">
        <template v-if="mode === 'AUTO'">
          <b>自动模式：</b>Agent 基于当前筛选的成交快照统计摘要、热力图分桶、MFE/MAE 离场效率与滑点偏差，自动扫描盈利优势区、失血黑洞区，并结合绑定策略的可调 EA 参数生成可证伪改进草案。
        </template>
        <template v-else>
          <b>人工协作模式：</b>输入你的交易直觉、怀疑的问题或希望重点排查的参数方向（例如"伦敦转美盘浮盈回吐严重，是否收紧追踪止损"），Agent 将结合数据证据验证假设并给出具体修改建议。
        </template>
      </div>

      <div v-if="mode === 'GUIDED'" class="guided-box">
        <div class="quick-prompts">
          <span class="prompt-label">快捷研究提示：</span>
          <el-button
            v-for="chip in quickPromptChips"
            :key="chip.label"
            size="small"
            plain
            @click="applyPromptChip(chip.prompt)"
          >
            {{ chip.label }}
          </el-button>
        </div>
        <el-input
          v-model="userPrompt"
          type="textarea"
          :rows="3"
          maxlength="600"
          show-word-limit
          placeholder="输入你想让 AI Agent 协助排查的数据规律或策略修改方向（例如：对比亚盘与美盘高点差下的止损触发频率，并基于当前 EA 参数给出 L1 调参区间建议）..."
        />
      </div>

      <div class="action-bar">
        <div class="context-hints">
          <span class="ctx-item">品种：<b>{{ symbol || 'XAUUSD' }}</b></span>
          <span v-if="timeframe" class="ctx-item">研究周期：<b>{{ timeframe }}</b></span>
          <span class="ctx-item">当前样本：<b>{{ sampleCount }}</b> 笔</span>
          <span v-if="boundParamNames.length > 0" class="ctx-item">
            可映射参数：<b>{{ boundParamNames.slice(0, 4).join('、') }}{{ boundParamNames.length > 4 ? '…' : '' }}</b>
          </span>
        </div>
        <el-button
          size="small"
          type="primary"
          :disabled="!isAdmin || (mode === 'GUIDED' && !userPrompt.trim())"
          :loading="loading"
          @click="handleRun"
        >
          {{ mode === 'AUTO' ? '启动 Agent 自动扫描找规律' : '提交提示词协作分析' }}
        </el-button>
      </div>

      <div v-if="latestDiagnosis" class="result-panel">
        <div class="result-meta">
          <el-tag size="small" type="success" effect="plain">最新诊断</el-tag>
          <span class="meta-text">
            {{ latestDiagnosis.provider }} / {{ latestDiagnosis.model }} · 样本 n={{ latestDiagnosis.sampleCount }} · {{ latestDiagnosis.latencyMs }}ms
          </span>
          <span class="meta-hash mono">SHA {{ latestDiagnosis.inputStatsSha256.slice(0, 12) }}</span>
        </div>

        <div class="zones-grid">
          <div class="zone-card zone-edge">
            <div class="zone-title">盈利优势规律 (Edge Zones)</div>
            <ul v-if="latestDiagnosis.findings.top_edge_zones?.length" class="zone-list">
              <li v-for="(item, idx) in latestDiagnosis.findings.top_edge_zones" :key="idx">{{ item }}</li>
            </ul>
            <div v-else class="zone-empty">当前样本尚未检出显著优势区间</div>
          </div>
          <div class="zone-card zone-bleed">
            <div class="zone-title">失血黑洞规律 (Bleed Zones)</div>
            <ul v-if="latestDiagnosis.findings.top_bleed_zones?.length" class="zone-list">
              <li v-for="(item, idx) in latestDiagnosis.findings.top_bleed_zones" :key="idx">{{ item }}</li>
            </ul>
            <div v-else class="zone-empty">当前样本尚未检出显著失血区间</div>
          </div>
        </div>

        <div v-if="latestDiagnosis.hypotheses?.length" class="hyp-section">
          <div class="hyp-header">策略修改建议草案（点击即可带入「第 3 步 自进化实验场」验证）</div>
          <div class="hyp-grid">
            <div v-for="(hyp, idx) in latestDiagnosis.hypotheses" :key="idx" class="hyp-item">
              <div class="hyp-top">
                <span class="hyp-title">{{ hyp.title }}</span>
                <el-tag size="small" type="warning" effect="plain">{{ hyp.target_slot }}</el-tag>
              </div>
              <div class="hyp-line"><b>数据证据：</b>{{ hyp.evidence_summary }}</div>
              <div class="hyp-line"><b>修改建议：</b>{{ hyp.proposed_change }}</div>
              <div class="hyp-line"><b>证伪标准：</b>{{ hyp.falsification_criteria }}</div>
              <div v-if="matchedParamsForHypothesis(hyp).length > 0" class="matched-params">
                <span class="matched-label">识别到可调 EA 参数：</span>
                <el-tag
                  v-for="p in matchedParamsForHypothesis(hyp)"
                  :key="p"
                  size="small"
                  type="primary"
                  effect="plain"
                  class="mono"
                >
                  {{ p }}
                </el-tag>
              </div>
              <div class="hyp-footer">
                <el-button
                  size="small"
                  type="primary"
                  plain
                  :disabled="!isAdmin"
                  @click="launchFromHypothesis(hyp)"
                >
                  应用建议发起自进化
                </el-button>
              </div>
            </div>
          </div>
        </div>
      </div>

      <div v-else class="empty-callout">
        尚未生成 AI 规律诊断。请先确认上方已导入成交数据（或点击“导入数据 → 加载测试夹具”体验），再点击右侧按钮启动 Agent 分析。
      </div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import type {
  AiResearchMode,
  DiagnosisHypothesis,
  DiagnosisRecord,
  EaProfileRecord,
  SeedCampaignDraft
} from '@/types/alphaRsi';

export interface AiCopilotRunPayload {
  researchMode: AiResearchMode;
  userPrompt: string;
  eaParamNames: string[];
}

const props = defineProps<{
  symbol: string;
  timeframe: string;
  sampleCount: number;
  boundProfile: EaProfileRecord | null;
  latestDiagnosis: DiagnosisRecord | null;
  loading: boolean;
  isAdmin: boolean;
}>();

const emit = defineEmits<{
  (e: 'run', payload: AiCopilotRunPayload): void;
  (e: 'open-drawer', diagnosis: DiagnosisRecord): void;
  (e: 'launch-evolution', draft: SeedCampaignDraft): void;
}>();

const mode = ref<AiResearchMode>('AUTO');
const userPrompt = ref('');

const quickPromptChips = [
  {
    label: '排查高点差/时段失血',
    prompt: '请重点分析不同交易盘口时段与点差/ATR 比例下的胜率和净期望差异，找出主要失血时段并建议可收紧的点差或时段过滤参数。'
  },
  {
    label: '优化止盈止损与浮盈回吐',
    prompt: '请结合 MFE/MAE 分布分析是否存在盈利单浮盈回吐或止损过紧被扫的问题，并针对已绑定的止盈/止损/追踪止损 EA 参数给出优化区间建议。'
  },
  {
    label: '对比多空方向规律差异',
    prompt: '请排查做多与做空在不同波动分位（ATR 分位）与趋势偏离下的期望差，判断是否存在单边过滤或非对称入场阈值改进空间。'
  },
  {
    label: '评估重大事件前后风险',
    prompt: '请评估高影响财经事件前后时间窗的盈亏与滑点损耗，判断是否需要调整事件静默窗口或波动率门控规则。'
  }
];

const boundParamNames = computed<string[]>(() => {
  if (!props.boundProfile?.paramBounds) return [];
  return Object.keys(props.boundProfile.paramBounds);
});

function applyPromptChip(prompt: string): void {
  userPrompt.value = prompt;
}

function handleRun(): void {
  emit('run', {
    researchMode: mode.value,
    userPrompt: mode.value === 'GUIDED' ? userPrompt.value.trim() : '',
    eaParamNames: boundParamNames.value
  });
}

function matchedParamsForHypothesis(hyp: DiagnosisHypothesis): string[] {
  if (boundParamNames.value.length === 0) return [];
  const corpus = `${hyp.title} ${hyp.rationale} ${hyp.proposed_change} ${hyp.evidence_summary}`.toLowerCase();
  return boundParamNames.value.filter((name) => corpus.includes(name.toLowerCase()));
}

function launchFromHypothesis(hyp: DiagnosisHypothesis): void {
  if (!props.latestDiagnosis) return;
  const level =
    hyp.target_slot === 'L2_DSL' || hyp.target_slot === 'L3_SLOT_CODE'
      ? hyp.target_slot
      : 'L1_SET';
  const matched = matchedParamsForHypothesis(hyp);
  emit('launch-evolution', {
    diagnosisId: props.latestDiagnosis.diagnosisId,
    campaignName: `${props.latestDiagnosis.symbol} · ${hyp.title}`.slice(0, 80),
    evolutionLevel: level,
    symbol: props.latestDiagnosis.symbol || props.symbol || 'XAUUSD',
    profileId: props.boundProfile?.profileId,
    strategyVersionId: props.boundProfile?.activeVersionId || undefined,
    timeframe: props.timeframe || props.boundProfile?.defaultTimeframe || 'M5',
    targetParamKeys: matched.length > 0 ? matched : undefined,
    researchPrompt: mode.value === 'GUIDED' && userPrompt.value.trim() ? userPrompt.value.trim() : hyp.rationale,
    proposedChangeSummary: hyp.proposed_change
  });
}
</script>

<style scoped>
.ai-copilot-card :deep(.el-card__body) {
  padding: 12px 14px;
}
.hdr-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.hdr-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}
.copilot-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.mode-intro {
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--text-secondary);
  background: var(--bg-subtle, rgba(148, 163, 184, 0.08));
  padding: 8px 12px;
  border-radius: 6px;
}
.guided-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.quick-prompts {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.prompt-label {
  font-size: 12px;
  color: var(--text-tertiary);
}
.action-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}
.context-hints {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  font-size: 12px;
  color: var(--text-secondary);
}
.ctx-item b {
  color: var(--text-primary);
}
.result-panel {
  border-top: 1px solid var(--border-hairline);
  padding-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.result-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
  color: var(--text-secondary);
}
.meta-hash {
  color: var(--text-tertiary);
  font-size: 11px;
}
.zones-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
@media (max-width: 960px) {
  .zones-grid {
    grid-template-columns: 1fr;
  }
}
.zone-card {
  border: 1px solid var(--border-hairline);
  border-radius: 8px;
  padding: 10px 12px;
}
.zone-edge {
  border-left: 3px solid #10b981;
}
.zone-bleed {
  border-left: 3px solid #ef4444;
}
.zone-title {
  font-size: 12.5px;
  font-weight: 600;
  margin-bottom: 6px;
}
.zone-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-secondary);
}
.zone-empty {
  font-size: 12px;
  color: var(--text-tertiary);
}
.hyp-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.hyp-header {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}
.hyp-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
@media (max-width: 1100px) {
  .hyp-grid {
    grid-template-columns: 1fr;
  }
}
.hyp-item {
  border: 1px solid var(--border-hairline);
  border-radius: 8px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.hyp-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 2px;
}
.hyp-title {
  font-weight: 600;
  font-size: 13px;
}
.hyp-line {
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-secondary);
}
.matched-params {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 4px;
}
.matched-label {
  font-size: 11.5px;
  color: var(--text-tertiary);
}
.hyp-footer {
  margin-top: 6px;
  display: flex;
  justify-content: flex-end;
}
.empty-callout {
  font-size: 12px;
  color: var(--text-tertiary);
  padding: 8px 10px;
  border: 1px dashed var(--border-hairline);
  border-radius: 6px;
}
</style>
