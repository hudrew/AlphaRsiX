<template>
  <section class="dialogue-workspace">
    <div class="dialogue-actions dialogue-mode" role="group" aria-label="对话研究模式">
      <el-button size="small" :type="mode === 'synthetic' ? 'primary' : 'default'" :aria-pressed="mode === 'synthetic'" @click="mode = 'synthetic'">合成演示</el-button>
      <el-button size="small" :type="mode === 'dev' ? 'primary' : 'default'" :aria-pressed="mode === 'dev'" @click="mode = 'dev'">正式 DEV</el-button>
    </div>
    <ResearchDialogueDevPanel v-if="mode === 'dev'" />
    <div v-show="mode === 'synthetic'" class="dialogue-workspace">
    <el-alert class="dialogue-notice" type="warning" show-icon :closable="false"
      title="合成演示 · 证据不足"
      description="仅验证流程，不使用真实报价，不推荐阈值，也不生成交易代码。" />
    <el-card shadow="never" aria-labelledby="factor-dialogue-heading">
      <template #header>
        <div class="card-hdr">
          <span id="factor-dialogue-heading" class="card-hdr-title" role="heading" aria-level="2">研究提问</span>
          <el-button size="small" :disabled="busy || isPending" @click="startNew">新会话</el-button>
        </div>
      </template>
      <div class="dialogue-composer">
        <label for="factor-question">你想验证什么？</label>
        <textarea id="factor-question" v-model="question" rows="4" maxlength="500" :disabled="busy || isPending"
          placeholder="例如：黄金在不同价位，过去 5 秒上涨多少美元后，未来 30 秒更容易顺势？" />
        <p class="subtext">默认用本地模板生成草稿，也可以直接编辑研究卡。</p>
        <label v-if="modelAvailable" class="confirm-rule">
          <input id="dialogue-use-local-model" v-model="useModel" type="checkbox" :disabled="!question.trim() || busy || isPending">
          仅本次使用已配置的本地模型
        </label>
        <p v-if="modelAvailable" class="subtext">勾选后，只有本次问题会发给已配置的本地模型，不会发送原始交易数据。请勿在问题中填写账户或密钥。</p>
        <el-button size="small" type="primary" :disabled="!question.trim() || busy || isPending" @click="generateCard">生成研究卡</el-button>
        <p v-if="draftSource" class="subtext" role="status">草稿来源：{{ draftSource === 'LOCAL_MODEL' ? '本地模型' : '本地模板' }}</p>
        <ul v-if="needsReview.length" class="subtext"><li v-for="(item, index) in needsReview" :key="index">{{ item }}</li></ul>
      </div>
    </el-card>
    <el-card shadow="never" aria-label="研究内容">
      <template #header>
        <div class="card-hdr">
          <span class="card-hdr-title">研究工作台</span>
          <nav class="dialogue-actions" aria-label="研究内容页签">
            <el-button v-for="(label, key) in tabs" :key="key" size="small"
              :type="tab === key ? 'primary' : 'default'" plain :aria-pressed="tab === key" @click="tab = key">{{ label }}</el-button>
          </nav>
        </div>
      </template>
        <el-alert v-if="error" type="error" :closable="false" :title="error" />
        <template v-if="tab === 'card'">
          <div class="rule-context">
            <h3 class="rule-summary">{{ questionSummary(card) }}</h3>
            <div class="dialogue-actions">
            <el-tag size="small" effect="plain"><span class="mono">{{ card.symbol }}</span></el-tag>
            <span class="subtext">触发前 15 分钟区间位置 · 有符号净位移首次越线</span>
            </div>
          </div>
          <fieldset :disabled="busy || isPending">
            <legend>编辑研究规则</legend>
            <div class="dialogue-fields">
              <label>观察窗（秒）<select v-model="card.observationSeconds"><option :value="5">5</option><option :value="10">10</option></select></label>
              <label>结果窗（秒）<select v-model="card.outcomeSeconds"><option :value="10">10</option><option :value="30">30</option></select></label>
              <label>触发方向<select v-model="card.direction"><option value="BOTH">双向</option><option value="LONG">向上</option><option value="SHORT">向下</option></select></label>
              <label v-for="field in thresholdFields" :key="field.key">{{ field.label }}
                <input v-model.number="card[field.key]" type="number" :min="field.min" :max="field.max" :step="field.step"
                  :aria-invalid="!!(issues[field.key] || issues.thresholdGrid)"
                  :aria-describedby="issues[field.key] ? 'dialogue-issue-' + field.key : issues.thresholdGrid ? 'dialogue-issue-threshold-grid' : undefined">
                <small v-if="issues[field.key]" :id="'dialogue-issue-' + field.key" class="field-issue">{{ issues[field.key] }}</small>
              </label>
            </div>
            <p v-if="issues.thresholdGrid" id="dialogue-issue-threshold-grid" class="field-issue" role="alert">{{ issues.thresholdGrid }}</p>
            <div class="dialogue-advanced">
              <el-button size="small" :aria-expanded="advancedOpen" aria-controls="dialogue-advanced-settings"
                @click="advancedOpen = !advancedOpen">{{ advancedOpen ? '收起高级设置' : '高级设置（报价与成本）' }}</el-button>
              <span v-if="advancedIssue && !advancedOpen" class="field-issue" role="alert">高级设置有待修正，暂不能运行。</span>
              <span v-else-if="!advancedOpen" class="subtext">有效期 {{ card.quoteAgeMs }} ms · 延迟 {{ card.delayMs }} ms · 往返佣金 {{ card.commissionUsd }} USD／单位 · 往返滑点 {{ card.slippageUsd }} USD／单位</span>
              <div v-show="advancedOpen" id="dialogue-advanced-settings" class="dialogue-fields">
                <label v-for="field in advancedFields" :key="field.key">{{ field.label }}
                  <input v-model.number="card[field.key]" type="number" :min="field.min" :max="field.max" :step="field.step"
                    :aria-invalid="!!issues[field.key]" :aria-describedby="issues[field.key] ? 'dialogue-issue-' + field.key : undefined">
                  <small v-if="issues[field.key]" :id="'dialogue-issue-' + field.key" class="field-issue">{{ issues[field.key] }}</small>
                </label>
              </div>
            </div>
            <label class="confirm-rule"><input v-model="confirmed" type="checkbox"> 我确认以上规则和成本仅用于合成演示</label>
          </fieldset>
          <div class="dialogue-actions">
            <el-button size="small" type="primary" :disabled="!canSubmit" @click="startRun">确认并运行</el-button>
            <span v-if="checkingData" class="subtext" role="status">正在检查演示数据…</span>
            <span v-else-if="capability" class="subtext">合成双边报价已就绪</span>
            <template v-else>
              <span v-if="capabilityError" class="field-issue" role="alert">{{ capabilityError }}</span>
              <span v-else class="subtext">确认演示数据可用后才能运行。</span>
              <el-button size="small" @click="checkData">重新检查数据</el-button>
            </template>
          </div>
        </template>
        <template v-else-if="tab === 'data'">
          <h3>数据检查</h3>
          <p v-if="capability">来源：合成双边报价 · 数据版本 <code>{{ capability.dataVersion }}</code></p>
          <p v-if="capability?.reason">{{ capability.reason }}</p>
          <p>正式券商 Tick、账户成本和独立样本外验证未接入此演示。缺少这些数据时，不推断可交易阈值。</p>
          <p v-if="capabilityError" role="alert">{{ capabilityError }}</p>
          <el-button size="small" :loading="checkingData" :disabled="checkingData" @click="checkData">重新检查数据</el-button>
        </template>
        <template v-else-if="tab === 'results'">
          <h3>回放结果</h3>
          <p v-if="!task">尚未取得任务。可在「研究卡」确认并运行，或从「版本」重新读取。</p>
          <template v-else>
            <p role="status">任务状态：{{ statusLabel[task.state] }}<span v-if="task.error"> · {{ task.error }}</span></p>
            <p class="subtext">冻结规则：{{ task.card.symbol }} · {{ questionSummary(task.card) }} · {{ task.dataVersion }}</p>
            <el-button size="small" type="danger" plain v-if="isPending" :disabled="busy" @click="cancel">取消排队或运行</el-button>
            <el-button size="small" :disabled="busy" @click="readCurrent()">刷新任务</el-button>
            <el-button size="small" v-if="['FAILED', 'CANCELLED'].includes(task.state)" :disabled="busy" @click="retry">按冻结规则重试</el-button>
            <template v-if="task.state === 'COMPLETED' && task.result?.disposition === 'INSUFFICIENT_EVIDENCE'">
              <el-button size="small" v-if="completedDemo(task)" @click="downloadDemoReceipt(task)">下载合成演示 JSON</el-button>
              <el-alert class="dialogue-notice" type="info" :closable="false" title="证据不足，不能给出盈利阈值。"
                description="以下仅为演示统计；不同阈值的事件可能重复，不能把单元格样本相加。" />
              <p v-if="!directions.length" class="subtext">此规则未产生可统计的演示事件。</p>
              <div v-for="direction in directions" :key="direction" class="dialogue-table">
                <table>
                  <caption>{{ direction === 'LONG' ? '向上' : '向下' }}触发 · 格内为事件数 / 顺势数 / 模拟净均值（USD）</caption>
                  <thead><tr><th scope="col">阈值（USD）</th><th v-for="band in bands" :key="band.key" scope="col">{{ band.label }}</th></tr></thead>
                  <tbody>
                    <tr v-for="threshold in thresholds" :key="threshold">
                      <th scope="row">{{ threshold }}</th>
                      <td v-for="band in bands" :key="band.key" :data-net="cellTone(direction, band.key, threshold)">{{ cellText(direction, band.key, threshold) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
          </template>
        </template>
        <template v-else>
          <h3>当前浏览器会话的运行版本</h3>
          <p>每次运行固定规则和数据版本。修改卡片后重新提交，不会覆盖历史结果。服务端只短期保留演示记录，重启可能丢失。</p>
          <el-button size="small" :disabled="busy" @click="refreshVersions">重新读取版本</el-button>
          <ul v-if="versions.length" class="dialogue-versions"><li v-for="id in versions" :key="id">
            <el-button size="small" type="primary" link :disabled="busy || isPending" @click="openVersion(id)">{{ id === activeId ? '当前 · ' : '' }}{{ id }}</el-button>
          </li></ul>
          <p v-else>当前会话暂无运行记录。</p>
          <p v-if="task">卡片指纹：<code class="fingerprint">{{ task.cardHash }}</code></p>
          <ResearchDialogueVersionCompare v-if="versions.length >= 2" :versions="versions" :read="readVersion" />
        </template>
    </el-card>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import ResearchDialogueDevPanel from '@/components/ResearchDialogueDevPanel.vue';
import ResearchDialogueVersionCompare from '@/components/ResearchDialogueVersionCompare.vue';
import { completedDemo, downloadDemoReceipt } from '@/api/dialogueReceipts';
import { useDialogueResearch } from '@/composables/useDialogueResearch';
import type { DialogueCard, DialogueCell, DialogueRun } from '@/api/dialogueResearch';

const {
  card, capability, capabilityError, modelAvailable, draftSource, needsReview, task, activeId, versions, busy, confirmed, error,
  checkingData, issues, isPending, canSubmit, checkData, resetSession, propose, submit, readCurrent, readVersion, cancel, retry, refreshVersions,
} = useDialogueResearch();

const tabs = { card: '研究卡', data: '数据检查', results: '结果', versions: '版本' } as const;
const mode = ref<'synthetic' | 'dev'>('synthetic');
const tab = ref<keyof typeof tabs>('card');
const question = ref('');
const useModel = ref(false);
const advancedOpen = ref(false);
const thresholdFields = [
  { key: 'thresholdMinUsd', label: '起始阈值（USD）', min: 0.01, max: 100, step: 0.01 },
  { key: 'thresholdMaxUsd', label: '结束阈值（USD）', min: 0.01, max: 100, step: 0.01 },
  { key: 'thresholdStepUsd', label: '阈值步长（USD）', min: 0.01, max: 100, step: 0.01 },
] as const;
const advancedFields = [
  { key: 'quoteAgeMs', label: '报价有效期（ms）', min: 100, max: 2000, step: 1 },
  { key: 'delayMs', label: '模拟延迟（ms）', min: 0, max: 2000, step: 1 },
  { key: 'commissionUsd', label: '往返佣金（USD／单位）', min: 0, max: 10, step: 0.01 },
  { key: 'slippageUsd', label: '往返滑点（USD／单位）', min: 0, max: 10, step: 0.01 },
] as const;
const advancedIssue = computed(() => advancedFields.some(field => !!issues.value[field.key]));
watch(advancedIssue, invalid => { if (invalid) advancedOpen.value = true; });

function questionSummary(rule: DialogueCard) {
  const direction = rule.direction === 'LONG' ? '向上' : rule.direction === 'SHORT' ? '向下' : '';
  return `过去 ${rule.observationSeconds} 秒${direction}位移 → 未来 ${rule.outcomeSeconds} 秒是否延续`;
}

const statusLabel: Record<DialogueRun['state'], string> = {
  QUEUED: '排队中', RUNNING: '回放中', COMPLETED: '已完成', FAILED: '失败', CANCELLED: '已取消',
};
const bands = [{ key: 'LOW', label: '区间低位' }, { key: 'MID', label: '区间中部' }, { key: 'HIGH', label: '区间高位' }] as const;
const cells = computed(() => task.value?.result?.cells ?? []);
const directions = computed(() => Array.from(new Set(cells.value.map(c => c.direction))));
const thresholds = computed(() => Array.from(new Set(cells.value.map(c => c.thresholdUsd))).sort((a, b) => a - b));
const cellKey = (dir: DialogueCell['direction'], band: DialogueCell['band'], threshold: number) => [dir, band, threshold].join(':');
const cellIndex = computed(() => new Map(cells.value.map(c => [cellKey(c.direction, c.band, c.thresholdUsd), c])));
watch(card, () => { confirmed.value = false; }, { deep: true, flush: 'sync' });

function cellTone(dir: DialogueCell['direction'], band: DialogueCell['band'], threshold: number) {
  const mean = cellIndex.value.get(cellKey(dir, band, threshold))?.netMeanUsd;
  return mean == null || mean === 0 ? 'neutral' : mean > 0 ? 'positive' : 'negative';
}

watch(question, () => { useModel.value = false; }, { flush: 'sync' });
watch(modelAvailable, available => { if (!available) useModel.value = false; }, { flush: 'sync' });

function generateCard() {
  const optedIn = useModel.value;
  useModel.value = false;
  return propose(question.value, optedIn);
}

function cellText(dir: DialogueCell['direction'], band: DialogueCell['band'], threshold: number) {
  const cell = cellIndex.value.get(cellKey(dir, band, threshold));
  if (!cell?.events) return '—';
  return [cell.events, cell.hits, cell.netMeanUsd?.toFixed(3) ?? '—'].join(' / ');
}

async function startRun() {
  await submit();
  if (task.value && !error.value) tab.value = 'results';
}

async function openVersion(id: string) {
  await readCurrent(id);
  if (task.value?.id === id) tab.value = 'results';
}

function startNew() {
  resetSession();
  question.value = '';
  useModel.value = false;
  advancedOpen.value = false;
  tab.value = 'card';
}
</script>

<style scoped>
.dialogue-workspace { display: grid; gap: 16px; min-width: 0; }
.dialogue-notice { margin-block: 0 12px; }
.dialogue-workspace > .dialogue-notice { margin-bottom: 0; }
.dialogue-workspace .card-hdr, .dialogue-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; }
.dialogue-actions :deep(.el-button + .el-button) { margin-left: 0; }
.dialogue-composer { display: grid; justify-items: start; gap: 8px; }
.dialogue-composer > p, .dialogue-composer > ul { margin: 0; }
.dialogue-composer > ul { padding-inline-start: 20px; }
.dialogue-composer textarea { width: 100%; resize: vertical; }
.dialogue-composer textarea, .dialogue-fields :is(input, select) {
  box-sizing: border-box; border: 1px solid var(--el-border-color);
  border-radius: var(--el-border-radius-base); color: var(--el-text-color-regular);
  background: var(--el-fill-color-blank); font: inherit; padding: 7px 10px;
}
.dialogue-composer textarea:focus-visible, .dialogue-fields :is(input, select):focus-visible {
  outline: 2px solid var(--el-color-primary); outline-offset: 1px;
}
.rule-context { margin-bottom: 12px; }
.dialogue-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(135px, 100%), 1fr)); gap: 12px; }
.dialogue-fields label { display: grid; gap: 4px; min-width: 0; color: var(--el-text-color-regular); }
.dialogue-fields :is(input, select) { min-width: 0; width: 100%; }
.dialogue-workspace fieldset { border: 0; padding: 0; margin: 0 0 12px; min-width: 0; }
.dialogue-workspace legend { font-size: 13px; font-weight: 600; margin: 0 0 8px; }
.rule-summary { color: var(--el-text-color-primary); font-size: 16px; margin: 0 0 6px; }
.dialogue-advanced { display: grid; gap: 8px; justify-items: start; margin-block: 12px; }
.dialogue-advanced .dialogue-fields { width: 100%; }
.field-issue { font-size: 12px; color: var(--el-color-danger); }
.dialogue-fields :is(input, select)[aria-invalid=true] { border-color: var(--el-color-danger); }
.confirm-rule { display: flex; align-items: baseline; gap: 6px; margin-top: 8px; }
.subtext { color: var(--text-tertiary, var(--el-text-color-secondary)); font-size: 12px; }
.dialogue-table { overflow-x: auto; margin: 12px 0; }
.dialogue-table table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; }
.dialogue-table :is(th,td) { border-bottom: 1px solid var(--el-border-color-lighter); padding: 8px 10px; text-align: right; }
.dialogue-table thead { background: var(--el-fill-color-light); color: var(--el-text-color-secondary); }
.dialogue-table td[data-net="positive"] { background: var(--el-color-success-light-9); }
.dialogue-table td[data-net="negative"] { background: var(--el-color-danger-light-9); }
.dialogue-table caption { text-align: left; padding: 8px 0; color: var(--el-text-color-secondary); font-size: 12px; }
.dialogue-versions { padding-left: 18px; }
.dialogue-versions :deep(button) { white-space: normal; overflow-wrap: anywhere; max-width: 100%; text-align: left; }
.fingerprint { overflow-wrap: anywhere; }
</style>
