import { computed, onMounted, onUnmounted, ref } from 'vue';
import { dialogueResearch, type DialogueCapability, type DialogueCard, type DialogueDraftSource, type DialogueRun } from '@/api/dialogueResearch';

const storageKey = 'alpharsix-dialogue-demo';
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const pending = (run?: DialogueRun) => run?.state === 'QUEUED' || run?.state === 'RUNNING';
const errorText = (e: unknown) => e instanceof Error ? e.message : '请求失败';
const defaults = (): DialogueCard => ({
  symbol: 'XAUUSD.s', observationSeconds: 5, outcomeSeconds: 10,
  thresholdMinUsd: 0.25, thresholdStepUsd: 0.25, thresholdMaxUsd: 1, direction: 'BOTH',
  priceLevelMode: 'RANGE_15M', quoteAgeMs: 1500, delayMs: 0, commissionUsd: 0, slippageUsd: 0,
});

function newSessionId(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, x => x.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}

function resume(): { sessionId: string; ids: string[] } {
  try {
    const saved = JSON.parse(sessionStorage.getItem(storageKey) || 'null');
    if (uuid.test(saved?.sessionId) && Array.isArray(saved?.ids) && saved.ids.every((id: unknown) =>
      typeof id === 'string' && uuid.test(id))) return { sessionId: saved.sessionId, ids: saved.ids.slice(0, 12) };
  } catch { /* Storage is optional. */ }
  return { sessionId: newSessionId(), ids: [] };
}

type IssueKey = 'thresholdMinUsd' | 'thresholdMaxUsd' | 'thresholdStepUsd' | 'thresholdGrid'
  | 'quoteAgeMs' | 'delayMs' | 'commissionUsd' | 'slippageUsd';

function validate(card: DialogueCard): Partial<Record<IssueKey, string>> {
  const within = (n: number, low: number, high: number) => Number.isFinite(n) && n >= low && n <= high;
  const cents = (n: number) => Math.abs(n * 100 - Math.round(n * 100)) < 0.0000001;
  const issues: Partial<Record<IssueKey, string>> = {};
  const thresholdKeys = ['thresholdMinUsd', 'thresholdMaxUsd', 'thresholdStepUsd'] as const;
  for (const key of thresholdKeys) {
    if (!within(card[key], 0.01, 100) || !cents(card[key])) issues[key] = '请输入 0.01–100，最多两位小数。';
  }
  if (!thresholdKeys.some(key => issues[key])) {
    if (card.thresholdMaxUsd < card.thresholdMinUsd) {
      issues.thresholdMaxUsd = '结束阈值不能小于起始阈值。';
    } else {
      const increments = (card.thresholdMaxUsd - card.thresholdMinUsd) / card.thresholdStepUsd;
      if (increments > 19.0000001 || Math.abs(increments - Math.round(increments)) > 0.0000001)
        issues.thresholdGrid = '阈值网格最多 20 个值，结束值须落在步长上。';
    }
  }
  if (!Number.isInteger(card.quoteAgeMs) || !within(card.quoteAgeMs, 100, 2000))
    issues.quoteAgeMs = '请输入 100–2000 的整数。';
  if (!Number.isInteger(card.delayMs) || !within(card.delayMs, 0, 2000))
    issues.delayMs = '请输入 0–2000 的整数。';
  for (const key of ['commissionUsd', 'slippageUsd'] as const) {
    if (!within(card[key], 0, 10) || !cents(card[key])) issues[key] = '请输入 0–10，最多两位小数。';
  }
  return issues;
}

export function useDialogueResearch() {
  let { sessionId, ids: initialVersions } = resume();
  const versions = ref(initialVersions);
  const card = ref<DialogueCard>(defaults());
  const capability = ref<DialogueCapability>();
  const checkingData = ref(false);
  const needsReview = ref<string[]>([]);
  const draftSource = ref<DialogueDraftSource>();
  const modelAvailable = computed(() => !checkingData.value && capability.value?.modelAvailable === true);
  const task = ref<DialogueRun>();
  const activeId = ref(versions.value[0] ?? '');
  const busy = ref(false);
  const confirmed = ref(false);
  const error = ref('');
  const capabilityError = ref('');
  const issues = computed(() => validate(card.value));
  const isPending = computed(() => pending(task.value));
  const canSubmit = computed(() => !!capability.value && !checkingData.value && confirmed.value && !Object.keys(issues.value).length && !isPending.value && !busy.value);
  let disposed = false;
  let revision = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;

  const isCurrent = (key: number) => !disposed && key === revision;

  function persist() {
    try { sessionStorage.setItem(storageKey, JSON.stringify({ sessionId, ids: versions.value })); }
    catch { /* In-memory session remains usable. */ }
  }

  function schedule() {
    clearTimeout(timer);
    if (!disposed && isPending.value) timer = setTimeout(() => void readCurrent(), 1200);
  }

  async function perform(action: (key: number) => Promise<void>) {
    if (busy.value || disposed) return;
    const key = ++revision;
    clearTimeout(timer);
    busy.value = true;
    error.value = '';
    try { await action(key); }
    catch (e) { if (isCurrent(key)) error.value = errorText(e); }
    finally {
      if (isCurrent(key)) {
        busy.value = false;
        schedule();
      }
    }
  }

  async function checkData() {
    if (disposed || checkingData.value) return;
    checkingData.value = true;
    capabilityError.value = '';
    try {
      const next = await dialogueResearch.capabilities();
      if (disposed) return;
      if (next?.classification !== 'SYNTHETIC' || next?.formalAvailable !== false ||
          next?.dataVersion !== 'synthetic-xauusd-v1') throw new Error('不支持的数据来源');
      capability.value = next;
    } catch (e) {
      if (!disposed) {
        capability.value = undefined;
        capabilityError.value = '无法确认演示数据：' + errorText(e);
      }
    } finally {
      if (!disposed) checkingData.value = false;
    }
  }

  function resetSession() {
    if (busy.value || isPending.value) return;
    clearTimeout(timer);
    revision++;
    sessionId = newSessionId();
    versions.value = [];
    activeId.value = '';
    task.value = undefined;
    card.value = defaults();
    confirmed.value = false;
    needsReview.value = [];
    draftSource.value = undefined;
    error.value = '';
    persist();
  }

  function propose(question: string, useModel = false) {
    const prompt = question.trim();
    if (!prompt || isPending.value) return;
    confirmed.value = false;
    needsReview.value = [];
    draftSource.value = undefined;
    const optedIn = useModel && modelAvailable.value;
    return perform(async key => {
      const draft = optedIn ? await dialogueResearch.draft(prompt, true) : await dialogueResearch.draft(prompt);
      if (!isCurrent(key)) return;
      if (!(draft?.source === 'LOCAL_TEMPLATE' || (optedIn && draft?.source === 'LOCAL_MODEL')) || draft.card?.symbol !== 'XAUUSD.s' ||
        draft.card?.priceLevelMode !== 'RANGE_15M' || !Array.isArray(draft.needsReview))
        throw new Error('未收到受支持的研究草稿。可手动填写研究卡。');
      card.value = draft.card;
      needsReview.value = draft.needsReview;
      draftSource.value = draft.source;
    });
  }

  function remember(next: DialogueRun) {
    if (!uuid.test(next?.id)) throw new Error('任务响应无效');
    activeId.value = next.id;
    task.value = next;
    versions.value = [next.id, ...versions.value.filter(id => id !== next.id)].slice(0, 12);
    persist();
  }

  function refreshVersions() {
    return perform(async key => {
      const recent = await dialogueResearch.list(sessionId);
      if (!isCurrent(key)) return;
      if (!Array.isArray(recent) || !recent.every(run => uuid.test(run?.id))) throw new Error('版本列表响应无效');
      const selected = recent.find(run => run.id === activeId.value) ?? recent[0];
      versions.value = recent.slice(0, 12).map(run => run.id);
      activeId.value = selected?.id ?? '';
      task.value = selected;
      persist();
    });
  }

  function submit() {
    if (!canSubmit.value || !capability.value) return;
    const frozenCard = { ...card.value };
    const version = capability.value.dataVersion;
    return perform(async key => {
      const next = await dialogueResearch.submit(sessionId, version, frozenCard);
      if (!isCurrent(key)) return;
      remember(next);
      confirmed.value = false;
    });
  }

  function readCurrent(id = activeId.value) {
    if (!id || !versions.value.includes(id)) return;
    return perform(async key => {
      if (id !== activeId.value) task.value = undefined;
      activeId.value = id;
      try {
        const next = await dialogueResearch.read(sessionId, id);
        if (isCurrent(key) && next?.id === id) task.value = next;
      } catch (e) {
        const status = (e as { status?: number } | null)?.status;
        if (isCurrent(key) && (status === 401 || status === 403 || status === 404)) task.value = undefined;
        throw e;
      }
    });
  }

  async function readVersion(id: string) {
    const owner = sessionId;
    if (disposed || !versions.value.includes(id)) throw new Error('该版本不属于当前会话');
    const next = await dialogueResearch.read(owner, id);
    if (disposed || owner !== sessionId || !versions.value.includes(id)) throw new Error('会话或版本已切换');
    return next;
  }

  function cancel() {
    if (!task.value || !isPending.value) return;
    const id = task.value.id;
    return perform(async key => {
      const next = await dialogueResearch.cancel(sessionId, id);
      if (isCurrent(key) && next?.id === id) task.value = next;
    });
  }

  function retry() {
    if (!task.value || !['FAILED', 'CANCELLED'].includes(task.value.state)) return;
    const id = task.value.id;
    return perform(async key => {
      const next = await dialogueResearch.retry(sessionId, id);
      if (isCurrent(key)) remember(next);
    });
  }

  onMounted(() => { persist(); void checkData(); void refreshVersions(); });
  onUnmounted(() => { disposed = true; clearTimeout(timer); });
  return {
    card, capability, capabilityError, modelAvailable, draftSource, needsReview, task, activeId, versions, busy, confirmed, error,
    checkingData, issues, isPending, canSubmit, checkData, resetSession, propose, submit, readCurrent, readVersion, cancel, retry, refreshVersions,
  };
}
