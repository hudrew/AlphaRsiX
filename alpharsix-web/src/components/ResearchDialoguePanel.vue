<template>
  <section class="dialogue-workspace">
    <div class="dialogue-notice" role="status"><strong>合成演示 · 证据不足</strong>。仅验证流程，不使用真实报价，不推荐阈值，也不生成交易代码。</div>
    <div class="dialogue-layout">
      <section class="dialogue-box" aria-labelledby="factor-dialogue-heading">
        <h2 id="factor-dialogue-heading">对话研究</h2>
        <label for="factor-question">你想验证什么？</label>
        <textarea id="factor-question" v-model="question" rows="4" maxlength="500" :disabled="busy || isPending"
          placeholder="例如：黄金在不同价位，过去 5 秒上涨多少美元后，未来 30 秒更容易顺势？" />
        <p class="subtext">默认用本地模板生成草稿，也可以直接编辑研究卡。</p>
        <label v-if="modelAvailable" class="confirm-rule">
          <input id="dialogue-use-local-model" v-model="useModel" type="checkbox" :disabled="!question.trim() || busy || isPending">
          仅本次使用已配置的本地模型
        </label>
        <p v-if="modelAvailable" class="subtext">勾选后，只有本次问题会发给已配置的本地模型，不会发送原始交易数据。请勿在问题中填写账户或密钥。</p>
        <button type="button" :disabled="!question.trim() || busy || isPending" @click="generateCard">生成研究卡</button>
        <p v-if="draftSource" class="subtext" role="status">草稿来源：{{ draftSource === 'LOCAL_MODEL' ? '本地模型' : '本地模板' }}</p>
        <ul v-if="needsReview.length" class="subtext"><li v-for="(item, index) in needsReview" :key="index">{{ item }}</li></ul>
        <button type="button" :disabled="busy || isPending" @click="startNew">新会话</button>
      </section>
      <section class="dialogue-box" aria-label="研究内容">
        <nav class="dialogue-tabs" aria-label="研究内容页签">
          <button v-for="(label, key) in tabs" :key="key" type="button" :aria-pressed="tab === key" @click="tab = key">{{ label }}</button>
        </nav>
        <p v-if="error" role="alert">{{ error }}</p>
        <template v-if="tab === 'card'">
          <p><strong>{{ card.symbol }}</strong> · 触发前 15 分钟区间位置 · 有符号净位移首次越线</p>
          <fieldset :disabled="busy || isPending">
            <legend>编辑研究规则</legend>
            <div class="dialogue-fields">
              <label>观察窗（秒）<select v-model="card.observationSeconds"><option :value="5">5</option><option :value="10">10</option></select></label>
              <label>结果窗（秒）<select v-model="card.outcomeSeconds"><option :value="10">10</option><option :value="30">30</option></select></label>
              <label>触发方向<select v-model="card.direction"><option value="BOTH">双向</option><option value="LONG">向上</option><option value="SHORT">向下</option></select></label>
              <label>起始阈值（USD）<input v-model.number="card.thresholdMinUsd" type="number" min="0.01" max="100" step="0.01"></label>
              <label>结束阈值（USD）<input v-model.number="card.thresholdMaxUsd" type="number" min="0.01" max="100" step="0.01"></label>
              <label>阈值步长（USD）<input v-model.number="card.thresholdStepUsd" type="number" min="0.01" max="100" step="0.01"></label>
              <label>报价有效期（100–2000 ms）<input v-model.number="card.quoteAgeMs" type="number" min="100" max="2000" step="1"></label>
              <label>模拟延迟（0–2000 ms）<input v-model.number="card.delayMs" type="number" min="0" max="2000" step="1"></label>
              <label>往返佣金（USD／单位）<input v-model.number="card.commissionUsd" type="number" min="0" max="10" step="0.01"></label>
              <label>往返滑点（USD／单位）<input v-model.number="card.slippageUsd" type="number" min="0" max="10" step="0.01"></label>
            </div>
            <p v-if="validation" role="alert">{{ validation }}</p>
            <label class="confirm-rule"><input v-model="confirmed" type="checkbox"> 我确认以上规则和成本仅用于合成演示</label>
          </fieldset>
          <button type="button" :disabled="!canSubmit" @click="startRun">确认并运行</button>
          <p v-if="!capability" class="subtext">确认演示数据可用后才能运行。</p>
        </template>
        <template v-else-if="tab === 'data'">
          <h3>数据检查</h3>
          <p v-if="capability">来源：合成双边报价 · 数据版本 <code>{{ capability.dataVersion }}</code></p>
          <p v-if="capability?.reason">{{ capability.reason }}</p>
          <p>正式券商 Tick、账户成本和独立样本外验证未接入此演示。缺少这些数据时，不推断可交易阈值。</p>
          <p v-if="capabilityError" role="alert">{{ capabilityError }}</p>
          <button type="button" @click="checkData">重新检查数据</button>
        </template>
        <template v-else-if="tab === 'results'">
          <h3>回放结果</h3>
          <p v-if="!task">尚未取得任务。可在「研究卡」确认并运行，或从「版本」重新读取。</p>
          <template v-else>
            <p role="status">任务状态：{{ statusLabel[task.state] }}<span v-if="task.error"> · {{ task.error }}</span></p>
            <p class="subtext">冻结规则：{{ task.card.symbol }} · 观察 {{ task.card.observationSeconds }} 秒 / 结果 {{ task.card.outcomeSeconds }} 秒 · {{ task.dataVersion }}</p>
            <button v-if="isPending" type="button" :disabled="busy" @click="cancel">取消排队或运行</button>
            <button type="button" :disabled="busy" @click="readCurrent()">刷新任务</button>
            <button v-if="['FAILED', 'CANCELLED'].includes(task.state)" type="button" :disabled="busy" @click="retry">按冻结规则重试</button>
            <template v-if="task.state === 'COMPLETED' && task.result?.disposition === 'INSUFFICIENT_EVIDENCE'">
              <button v-if="completedDemo(task)" type="button" @click="downloadDemoReceipt(task)">下载合成演示 JSON</button>
              <p><strong>证据不足，不能给出盈利阈值。</strong> 以下仅为演示统计；不同阈值的事件可能重复，不能把单元格样本相加。</p>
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
          <button type="button" :disabled="busy" @click="refreshVersions">重新读取版本</button>
          <ul v-if="versions.length" class="dialogue-versions"><li v-for="id in versions" :key="id">
            <button type="button" :disabled="busy || isPending" @click="openVersion(id)">{{ id === activeId ? '当前 · ' : '' }}{{ id }}</button>
          </li></ul>
          <p v-else>当前会话暂无运行记录。</p>
          <p v-if="task">卡片指纹：<code class="fingerprint">{{ task.cardHash }}</code></p>
          <ResearchDialogueVersionCompare v-if="versions.length >= 2" :versions="versions" :read="readVersion" />
        </template>
      </section>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import ResearchDialogueVersionCompare from '@/components/ResearchDialogueVersionCompare.vue';
import { completedDemo, downloadDemoReceipt } from '@/api/dialogueReceipts';
import { useDialogueResearch } from '@/composables/useDialogueResearch';
import type { DialogueCell, DialogueRun } from '@/api/dialogueResearch';

const {
  card, capability, capabilityError, modelAvailable, draftSource, needsReview, task, activeId, versions, busy, confirmed, error,
  validation, isPending, canSubmit, checkData, resetSession, propose, submit, readCurrent, readVersion, cancel, retry, refreshVersions,
} = useDialogueResearch();

const tabs = { card: '研究卡', data: '数据检查', results: '结果', versions: '版本' } as const;
const tab = ref<keyof typeof tabs>('card');
const question = ref('');
const useModel = ref(false);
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
  tab.value = 'card';
}
</script>

<style scoped>
.dialogue-notice { background: var(--el-color-warning-light-9); color: var(--el-text-color-primary); padding: 12px; border-radius: 6px; }
.dialogue-layout { display: grid; grid-template-columns: minmax(220px, 1fr) minmax(0, 2fr); gap: 16px; margin-top: 16px; }
.dialogue-box { background: var(--el-bg-color); border: 1px solid var(--el-border-color); border-radius: 8px; padding: 16px; min-width: 0; }
.dialogue-box h2, .dialogue-box h3 { margin: 0 0 12px; }
.dialogue-box textarea { box-sizing: border-box; resize: vertical; width: 100%; margin-top: 8px; }
.dialogue-box button { color: var(--el-text-color-primary); background: var(--el-fill-color-blank); border: 1px solid var(--el-border-color); border-radius: 5px; padding: 5px 9px; margin: 4px 6px 4px 0; cursor: pointer; }
.dialogue-box button[aria-pressed="true"] { border-color: var(--el-color-primary); color: var(--el-color-primary); }
.dialogue-box button:disabled { opacity: .55; cursor: not-allowed; }
.dialogue-box :is(textarea, input:not([type=checkbox]), select) { color: var(--el-text-color-primary); background: var(--el-fill-color-blank); padding: 5px; border: 1px solid var(--el-border-color); border-radius: 4px; }
.dialogue-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 12px; }
.dialogue-fields label { display: grid; gap: 4px; min-width: 0; }
.dialogue-box fieldset { border: 1px solid var(--el-border-color); margin: 0 0 8px; }
.confirm-rule { display: block; margin-top: 12px; }
.subtext { color: var(--el-text-color-secondary); }
.dialogue-table { overflow-x: auto; margin: 12px 0; }
.dialogue-table table { width: 100%; border-collapse: collapse; }
.dialogue-table :is(th,td) { border: 1px solid var(--el-border-color); padding: 6px; text-align: center; }
.dialogue-table td { background: var(--el-fill-color-light); }
.dialogue-table td[data-net="positive"] { background: var(--el-color-success-light-9); }
.dialogue-table td[data-net="negative"] { background: var(--el-color-danger-light-9); }
.dialogue-table caption { padding: 6px; }
.dialogue-versions { padding-left: 18px; }
.fingerprint { overflow-wrap: anywhere; }
@media (max-width: 850px) { .dialogue-layout { grid-template-columns: minmax(0, 1fr); } }
</style>
