<template>
  <div class="dev-panel">
    <el-alert type="info" show-icon :closable="false" title="正式 DEV · 仅供人工评审"
      description="在训练期选择候选，在 VALID 期按冻结规则比较。只展示汇总证据，不提供原始报价、独立盲测、策略下发或实盘操作。" />
    <el-card shadow="never" aria-labelledby="dialogue-dev-ready">
      <template #header>
        <div class="dev-header">
          <h3 id="dialogue-dev-ready">数据就绪与排队</h3>
          <el-button size="small" :loading="checking" :disabled="checking || busy" @click="checkReady">重新检查</el-button>
        </div>
      </template>
      <p v-if="checking" class="dev-muted" role="status">正在检查正式 DEV 排队条件…</p>
      <el-alert v-else-if="readinessError" :title="readinessError" type="warning" :closable="false" show-icon />
      <el-alert v-else-if="!ready" :title="readinessNote" type="warning" :closable="false" show-icon />
      <template v-else>
        <p class="dev-muted" role="status">已批准，可排队。执行器运行时会独立复核签名和输入；这里不代表执行器在线或已读取数据。</p>
        <div class="dev-fields">
          <label for="dialogue-dev-input">已批准的研究输入</label>
          <select id="dialogue-dev-input" v-model="inputId" :disabled="busy">
            <option value="" disabled>选择已冻结的输入</option>
            <option v-for="item in readyInputs" :key="item.id" :value="item.id">{{ item.label }}</option>
          </select>
        </div>
        <dl v-if="input" class="dev-fingerprints">
          <div v-if="input.venue || input.brokerSymbol"><dt>券商与品种</dt><dd>{{ input.venue }} · {{ input.brokerSymbol }}</dd></div>
          <div v-if="input.train"><dt>TRAIN（左闭右开）</dt><dd>{{ timeLabel(input.train.fromUtcMs) }} 至 {{ timeLabel(input.train.toUtcMs) }}</dd></div>
          <div v-if="input.validation"><dt>VALID（左闭右开）</dt><dd>{{ timeLabel(input.validation.fromUtcMs) }} 至 {{ timeLabel(input.validation.toUtcMs) }}</dd></div>
          <div v-if="input.costsVerified === true"><dt>成本口径</dt><dd>签名输入已标记核验</dd></div>
          <div v-if="input.card"><dt>冻结研究卡</dt><dd>{{ input.card.observationSeconds }} 秒观察 / {{ input.card.outcomeSeconds }} 秒结算，
            {{ input.card.thresholdMinUsd }}–{{ input.card.thresholdMaxUsd }} USD（步长 {{ input.card.thresholdStepUsd }}），延迟 {{ input.card.delayMs }} ms</dd></div>
          <div><dt>冻结计划 SHA-256</dt><dd><code>{{ input.planSha256 }}</code></dd></div>
          <div><dt>证据 SHA-256</dt><dd><code>{{ input.evidenceSha256 }}</code></dd></div>
        </dl>
        <div class="dev-actions">
          <label class="dev-confirm">
            <input v-model="confirmed" type="checkbox" :disabled="!input || busy" />
            我确认使用上述签名输入和冻结计划，仅运行正式 DEV。
          </label>
          <el-button size="small" type="primary" :loading="busy" :disabled="!canSubmit" @click="submit">提交正式 DEV</el-button>
        </div>
      </template>
      <p v-if="receipt" role="status" class="dev-muted">{{ receipt }}</p>
      <el-alert v-if="submitError" type="warning" :title="submitError" :closable="false" show-icon />
    </el-card>
    <el-card shadow="never" aria-labelledby="dialogue-dev-runs">
      <template #header>
        <div class="dev-header">
          <h3 id="dialogue-dev-runs">任务与对照结果</h3>
          <el-button size="small" :loading="reading" :disabled="reading || busy" @click="refreshRuns">刷新任务</el-button>
        </div>
      </template>
      <p class="dev-muted">已排队的任务由服务端保存。刷新页面或重新进入本功能后，可重新读取本人可见的任务。</p>
      <el-alert v-if="runsError" :title="runsError" type="warning" :closable="false" show-icon />
      <p v-else-if="!runs.length && !reading" class="dev-muted">暂无正式 DEV 任务。</p>
      <ul v-if="runs.length" class="dev-runs">
        <li v-for="run in runs" :key="run.id">
          <el-button size="small" :type="selectedId === run.id ? 'primary' : 'default'" :aria-pressed="selectedId === run.id"
            :disabled="busy" @click="openRun(run.id)">{{ run.id }}</el-button>
          <el-tag size="small" effect="plain" type="info">{{ runStatus(run.status) }}</el-tag>
          <span class="dev-muted">{{ timeLabel(run.createdAt) }}</span>
        </li>
      </ul>
      <section v-if="current" class="dev-result" aria-label="所选 DEV 任务">
        <div class="dev-header">
          <h4>任务 {{ current.id }}</h4>
          <el-button v-if="pending(current)" type="danger" size="small" plain :disabled="busy" @click="cancelRun">取消任务</el-button>
          <el-button v-else-if="canRetry(current)" size="small" :disabled="busy" @click="retryRun">按冻结输入重试</el-button>
        </div>
        <p role="status">状态：{{ runStatus(current.status) }}<template v-if="current.reasonCode"> · {{ reasonLabel(current.reasonCode) }}</template></p>
        <template v-if="result">
          <el-alert type="info" :closable="false" :title="verdictLabel(result.verdict)"
            description="这不是上线批准、交易建议或盈利证明。过滤掉的机会按零计入同一机会集；诊断下界不替代独立验证。" />
          <dl class="dev-fingerprints">
            <div><dt>报告 SHA-256</dt><dd><code>{{ result.reportSha256 }}</code></dd></div>
            <div><dt>冻结计划 SHA-256</dt><dd><code>{{ result.planSha256 }}</code></dd></div>
            <div><dt>证据 SHA-256</dt><dd><code>{{ result.evidenceSha256 }}</code></dd></div>
            <div v-if="hash(result.sourceSha256)"><dt>来源证明 SHA-256</dt><dd><code>{{ result.sourceSha256 }}</code></dd></div>
            <div v-if="hash(result.baselineSha256)"><dt>原 EA 基线 SHA-256</dt><dd><code>{{ result.baselineSha256 }}</code></dd></div>
            <div v-if="hash(result.costSha256)"><dt>成本证明 SHA-256</dt><dd><code>{{ result.costSha256 }}</code></dd></div>
          </dl>
          <p v-if="result.candidate && candidateBand(result.candidate.band)" class="dev-muted">
            TRAIN 冻结候选：{{ candidateBand(result.candidate.band) }}区间，{{ usd(result.candidate.thresholdUsd) }} USD。此阈值不是交易建议。
          </p>
          <div v-for="[partition, score] in partitions" :key="partition" class="dev-table">
            <table>
              <caption>{{ partition }} 对照 · 按同一机会集计算</caption>
              <thead><tr><th scope="col">处理方式</th><th scope="col">接受机会 / 总机会</th><th scope="col">接受 UTC 日</th><th scope="col">每机会净均值（USD）</th></tr></thead>
              <tbody>
                <tr v-for="row in ruleRows(score)" :key="row.label"><th scope="row">{{ row.label }}</th>
                  <td>{{ count(row.accepted) }} / {{ count(score.opportunities) }}</td><td>{{ count(row.days) }}</td><td>{{ usd(row.mean) }}</td></tr>
              </tbody>
            </table>
            <p class="dev-muted">样本 {{ count(score.utcDays) }} 个 UTC 日；价位阈值的 UTC 日增量诊断下界：相对原 EA {{ usd(score.lowerVsBaselineUsd) }} USD，较普通动量 {{ usd(score.lowerVsOrdinaryUsd) }} USD。</p>
          </div>
          <p v-if="!partitions.length" class="dev-muted">本次未返回可展示的分组统计。未显示的指标不按零处理。</p>
        </template>
        <p v-else-if="current.status === 'SUCCEEDED'" class="dev-muted">任务已完成，但结果证据不可核验，未展示统计。</p>
      </section>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { createLatestRequestGuard } from '@/composables/latestRequest';
import { usePolling } from '@/composables/usePolling';
import { formatUtc } from '@/api/client';
import { dialogueDev, type DialogueDevReadiness, type DialogueDevRun, type DialogueDevScore } from '@/api/dialogueDev';

const readiness = ref<DialogueDevReadiness>();
const readinessError = ref('');
const checking = ref(false);
const busy = ref(false);
const reading = ref(false);
const inputId = ref('');
const confirmed = ref(false);
const runs = ref<DialogueDevRun[]>([]);
const selectedId = ref('');
const receipt = ref('');
const submitError = ref('');
const runsError = ref('');
const readyGuard = createLatestRequestGuard();
const runGuard = createLatestRequestGuard();
let readyRequest: AbortController | undefined;
let runRequest: AbortController | undefined;
let key = '';
let accessEpoch = 0;
let disposed = false;

const hash = (value: unknown) => typeof value === 'string' && /^[0-9a-f]{64}$/.test(value);
const identifier = (value: unknown) => typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value);
const readyInputs = computed(() => (Array.isArray(readiness.value?.inputs) ? readiness.value.inputs : []).filter(item =>
  identifier(item.id) && typeof item.label === 'string' && !!item.label.trim() && item.label.length <= 120
  && hash(item.planSha256) && hash(item.evidenceSha256) && item.costsVerified !== false));
const ready = computed(() => readiness.value?.available === true && readiness.value.reasonCode === 'READY' && readyInputs.value.length > 0);
const readinessNote = computed(() => reasonLabel(readiness.value?.reasonCode === 'READY' ? 'DEV_NO_APPROVED_INPUT' : readiness.value?.reasonCode));
const input = computed(() => readyInputs.value.find(item => item.id === inputId.value));
const canSubmit = computed(() => ready.value && !checking.value && !busy.value && !!input.value && confirmed.value);
const current = computed(() => runs.value.find(run => run.id === selectedId.value));
const result = computed(() => {
  const r = current.value?.result;
  return current.value?.status === 'SUCCEEDED' && r?.stage === 'DEV' &&
    hash(r.reportSha256) && hash(r.planSha256) && hash(r.evidenceSha256) ? r : null;
});
const partitions = computed(() => ([
  ['TRAIN', result.value?.training], ['VALID', result.value?.validation],
] as const).filter((entry): entry is readonly [typeof entry[0], DialogueDevScore] => !!entry[1]));

function reasonLabel(reason?: string) {
  return ({
    DEV_DISABLED: '正式 DEV 尚未启用。',
    DEV_QUEUE_DISABLED: '正式 DEV 队列已停用，不接受新任务。',
    DEV_STORE_UNAVAILABLE: '正式研究任务库不可用；未回退为演示。',
    DEV_NO_APPROVED_INPUT: '未发现已批准的正式 DEV 输入。',
    DEV_INPUT_CHANGED: '输入已变更，需重新检查和确认。',
    DEV_INPUT_UNAVAILABLE: '已批准输入暂不可用，需重新核验。',
    DEV_EXECUTION_FAILED: '正式回放未完成；无可展示的可信结果。',
    DEV_CANCELLED: '任务已取消。',
    INPUT_NOT_MOUNTED: '执行器未找到已批准的只读输入。',
    INPUT_INVALID: '执行器未通过输入签名或完整性检查。',
    EXECUTION_FAILED: '执行器未能完成回放。',
    REPORT_INVALID: '回放报告未通过证据核验。',
    WORKER_EXPIRED: '执行器租约已过期，未报告有效结果。',
  } as Record<string, string>)[reason ?? ''] ?? '暂不能确认正式 DEV 状态。';
}
function canRetry(run: DialogueDevRun): run is DialogueDevRun & { attempt: number } {
  return run.status === 'FAILED' && typeof run.attempt === 'number' && Number.isSafeInteger(run.attempt) && run.attempt >= 1 && run.attempt < 3;
}
function candidateBand(band: string) { return ({ LOW: '低', MID: '中', HIGH: '高' } as Record<string, string>)[band]; }
function pending(run: DialogueDevRun) { return run.status === 'QUEUED' || run.status === 'RUNNING'; }
function runStatus(status: string) {
  return ({ QUEUED: '排队', RUNNING: '运行中', SUCCEEDED: '已完成', FAILED: '失败', CANCELLED: '已取消' } as Record<string, string>)[status] ?? '未知';
}
function verdictLabel(verdict: string) {
  return ({
    REVIEW_CANDIDATE: '候选有支持证据 · 仅供复核',
    INSUFFICIENT_EVIDENCE: '证据不足，不给出可交易阈值',
    INCONCLUSIVE: '证据不充分，不进入下一步',
    COSTS_UNVERIFIED: '成本未核验，不能形成结论',
  } as Record<string, string>)[verdict] ?? '已返回 DEV 证据 · 仅供人工复核';
}
const count = (value: unknown) => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0 ? String(value) : '—';
const usd = (value: unknown) => typeof value === 'number' && Number.isFinite(value) ? value.toFixed(3) : '—';
const timeLabel = (value: string | number) => formatUtc(value) === '--' ? '时间未知' : formatUtc(value) + ' UTC';
function ruleRows(score: DialogueDevScore) {
  return [
    { label: '原 EA 基线', accepted: score.opportunities, days: score.utcDays, mean: score.baselineMeanUsd },
    { label: '普通动量过滤', accepted: score.ordinaryAccepted, days: score.ordinaryAcceptedDays, mean: score.ordinaryMeanUsd },
    { label: '价位阈值过滤', accepted: score.candidateAccepted, days: score.candidateAcceptedDays, mean: score.candidateMeanUsd },
  ];
}
function cancelReadyRead() {
  readyGuard.invalidate();
  readyRequest?.abort();
  readyRequest = undefined;
}
function cancelRunRead() {
  runGuard.invalidate();
  runRequest?.abort();
  runRequest = undefined;
}
function authDenied(cause: unknown) {
  const status = cause && typeof cause === 'object' ? (cause as { status?: number }).status : undefined;
  if (status !== 401 && status !== 403) return false;
  ++accessEpoch;
  cancelReadyRead();
  cancelRunRead();
  checking.value = reading.value = busy.value = false;
  readiness.value = undefined;
  runs.value = [];
  selectedId.value = inputId.value = receipt.value = submitError.value = '';
  runsError.value = readinessError.value = '需要研究管理权限。重新登录后可再检查。';
  return true;
}
const timer = (controller: AbortController) => window.setTimeout(() => controller.abort(), 10_000);
async function checkReady() {
  if (disposed || checking.value || busy.value) return;
  const hasRead = readyGuard.begin();
  const controller = new AbortController();
  readyRequest = controller;
  const timeout = timer(controller);
  checking.value = true;
  readinessError.value = '';
  try {
    const before = input.value;
    const next = await dialogueDev.readiness(controller.signal);
    if (!hasRead()) return;
    readiness.value = next;
    if (!ready.value || !input.value || before?.planSha256 !== input.value.planSha256 ||
        before?.evidenceSha256 !== input.value.evidenceSha256) {
      confirmed.value = false;
      key = '';
    }
    if (!input.value) inputId.value = '';
  } catch (cause) {
    if (!hasRead() || authDenied(cause)) return;
    readiness.value = undefined;
    confirmed.value = false;
    readinessError.value = '无法检查正式 DEV 排队条件，未沿用上次批准状态。';
  } finally {
    window.clearTimeout(timeout);
    if (hasRead()) { checking.value = false; readyRequest = undefined; }
  }
}
function acceptRun(run: DialogueDevRun) {
  if (!identifier(run?.id) || !identifier(run.inputId)) throw new Error('Invalid DEV run');
  runs.value = [run, ...runs.value.filter(item => item.id !== run.id)].slice(0, 50);
  selectedId.value = run.id;
}
async function readRuns(id?: string) {
  if (disposed || busy.value) return;
  cancelRunRead();
  const hasRead = runGuard.begin();
  const controller = new AbortController();
  runRequest = controller;
  const timeout = timer(controller);
  reading.value = true;
  runsError.value = '';
  try {
    if (id) {
      const run = await dialogueDev.read(id, controller.signal);
      if (hasRead() && run.id === id) acceptRun(run);
    } else {
      const data = await dialogueDev.list(controller.signal);
      if (!hasRead()) return;
      runs.value = (data.runs ?? []).filter(run => identifier(run.id) && identifier(run.inputId)).slice(0, 50);
      if (!current.value) selectedId.value = runs.value[0]?.id ?? '';
    }
  } catch (cause) {
    if (!hasRead() || authDenied(cause)) return;
    runsError.value = '无法读取当前任务状态，下方若有内容仅为此前结果。';
  } finally {
    window.clearTimeout(timeout);
    if (hasRead()) { reading.value = false; runRequest = undefined; }
  }
}
const refreshRuns = () => readRuns();
const openRun = (id: string) => readRuns(id);
watch(inputId, () => { confirmed.value = false; key = ''; }, { flush: 'sync' });

async function submit() {
  if (!canSubmit.value || !input.value) return;
  const submitId = input.value.id;
  const epoch = accessEpoch;
  cancelRunRead();
  reading.value = false;
  if (!key) {
    // Self-hosted HTTP may not expose randomUUID; getRandomValues remains available.
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('');
    key = [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
  }
  busy.value = true;
  submitError.value = receipt.value = '';
  try {
    const run = await dialogueDev.submit(submitId, key);
    if (disposed || epoch !== accessEpoch) return;
    acceptRun(run);
    confirmed.value = false;
    key = '';
    receipt.value = '已收到任务回执。提交完成与任务执行结果是两个状态。';
  } catch (cause) {
    if (disposed || epoch !== accessEpoch || authDenied(cause)) return;
    submitError.value = '提交未能确认。可刷新任务核对；重试会沿用同一请求标识。';
  } finally {
    if (!disposed && epoch === accessEpoch) busy.value = false;
  }
}

async function retryRun() {
  const run = current.value;
  if (busy.value || !run || !canRetry(run)) return;
  const epoch = accessEpoch;
  cancelRunRead();
  reading.value = false;
  busy.value = true;
  runsError.value = '';
  try {
    const reply = await dialogueDev.retry(run.id, run.attempt);
    if (!disposed && epoch === accessEpoch && reply.id === run.id) acceptRun(reply);
  } catch (cause) {
    if (!disposed && epoch === accessEpoch && !authDenied(cause)) runsError.value = '重试未确认。请重新读取任务状态。';
  } finally {
    if (!disposed && epoch === accessEpoch) busy.value = false;
  }
}

async function cancelRun() {
  const run = current.value;
  if (busy.value || !run || !pending(run)) return;
  const epoch = accessEpoch;
  cancelRunRead();
  reading.value = false;
  busy.value = true;
  submitError.value = '';
  try {
    const reply = await dialogueDev.cancel(run.id);
    if (!disposed && epoch === accessEpoch && reply.id === run.id) acceptRun(reply);
  } catch (cause) {
    if (!disposed && epoch === accessEpoch && !authDenied(cause)) runsError.value = '取消未确认。请重新读取任务状态。';
  } finally {
    if (!disposed && epoch === accessEpoch) busy.value = false;
  }
}

usePolling(() => {
  if (!busy.value && !reading.value && runs.value.some(pending) && document.visibilityState !== 'hidden') return refreshRuns();
}, 3_000, { immediate: false });
onMounted(() => { void checkReady(); void refreshRuns(); });
onUnmounted(() => { disposed = true; cancelReadyRead(); cancelRunRead(); });
</script>

<style scoped>
.dev-panel, .dev-result { display: grid; gap: 12px; min-width: 0; }
.dev-header, .dev-actions, .dev-runs > li { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.dev-header { justify-content: space-between; }
.dev-header h3, .dev-header h4 { margin: 0; color: var(--text-primary); font-size: 14px; }
.dev-muted { color: var(--text-tertiary); font-size: 12px; }
.dev-fields, .dev-confirm { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 0 0 10px; }
.dev-fields select { max-width: 100%; min-height: 28px; border: 1px solid var(--border-hairline); border-radius: 6px; background: var(--bg-card); color: var(--text-primary); }
.dev-fingerprints { display: grid; gap: 6px 12px; margin: 8px 0; color: var(--text-secondary); font-size: 12px; }
.dev-fingerprints div { display: flex; flex-wrap: wrap; gap: 4px 10px; min-width: 0; }
.dev-fingerprints dd { margin: 0; overflow-wrap: anywhere; }
.dev-runs { display: grid; list-style: none; gap: 6px; padding: 0; }
.dev-runs > li { border-bottom: 1px solid var(--border-hairline); padding: 6px 0; }
.dev-runs :deep(button) { max-width: 100%; height: auto; min-height: 24px; white-space: normal; overflow-wrap: anywhere; }
.dev-result { margin-top: 14px; padding-top: 10px; border-top: 1px solid var(--border-hairline); overflow-wrap: anywhere; }
.dev-table { overflow-x: auto; max-width: 100%; }
.dev-table table { min-width: 400px; width: 100%; border-collapse: collapse; font-size: 12px; color: var(--text-secondary); }
.dev-table caption, .dev-table td, .dev-table th { text-align: left; padding: 8px; border-bottom: 1px solid var(--border-hairline); }
.dev-table caption { font-weight: 600; color: var(--text-primary); }
</style>
