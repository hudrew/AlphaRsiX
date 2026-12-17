<template>
  <section v-if="context" class="copilot-page">
    <strong>当前页助手<span v-if="context.symbol"> · {{ context.symbol }} {{ context.timeframe }}</span></strong>
    <p>{{ help }}</p>
    <button v-if="ready" type="button" :disabled="busy" @click="run">{{ busy ? '分析中…' : action.label }}</button>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="result">
      <p>{{ result.status !== 'REVIEW_ONLY' ? '完整分析暂不可用，以下仅供人工复核。' : '结果仅供人工复核。' }}</p>
      <p v-if="result.assessment?.reasoningSummary">{{ result.assessment.reasoningSummary }}</p>
      <ul v-if="result.hints?.length"><li v-for="(hint, i) in result.hints" :key="i">{{ hint }}</li></ul>
    </template>
  </section>
  <p v-else class="copilot-page">打开图表、矩阵、Alpha 研究或 MT5 回测页，可使用当前页助手。</p>
</template>
<script setup lang="ts">
import { computed, ref, watch, onScopeDispose } from 'vue';
import { apiRequest } from '@/api/client';
import { useCopilotContextStore, type CopilotPage } from '@/stores/copilotContextStore';

interface Result {
  disposition: string;
  status: string;
  assessment?: {reasoningSummary: string};
  hints?: string[];
}
const props = withDefaults(defineProps<{routeName?:string|symbol;active?:boolean}>(),{active:true});
const store = useCopilotContextStore();
const context = computed(() => props.active && store.context?.page === props.routeName ? store.context : undefined);
const instructions = {
  chart: {intent:'EXPLAIN_MARKET',label:'解读当前品种和周期'},
  matrix: {intent:'EXPLAIN_MARKET',label:'解读当前品种和周期'},
  research: {intent:'SUGGEST_FACTORS',label:'根据开发摘要提出因子假设'},
  'mt5-backtest': {intent:'DIAGNOSE_DRAWDOWN',label:'分析所选回测的回撤'}
} as const;
const action = computed(() => instructions[context.value?.page ?? 'chart']);
const ready = computed(() => {
  const c=context.value;
  return !!(c?.symbol && c.timeframe && (c.page !== 'research' || c.trialId)
    && (c.page !== 'mt5-backtest' || c.jobId));
});
const help = computed(() => {
  const page: CopilotPage | undefined = context.value?.page;
  if (page === 'research' && !ready.value) return '请选择已完成的开发区 TRAIN 摘要。保留区不进入助手。';
  if (page === 'mt5-backtest' && !ready.value) return '请在回测任务列表中选择一个已完成任务。';
  return '仅发送当前品种、周期及所选任务编号；不发送原始数据或文件路径。';
});
const busy=ref(false), error=ref(''), result=ref<Result>();
let version=0;
function invalidate() {version++; busy.value=false; error.value=''; result.value=undefined;}
watch(context,invalidate,{flush:'sync'});
onScopeDispose(invalidate);
async function run() {
  const selected=context.value;
  if (!ready.value || !selected || busy.value) return;
  const current=++version;
  busy.value=true; error.value=''; result.value=undefined;
  const {symbol,timeframe,page,jobId,trialId}=selected;
  const pageContext={page,intent:action.value.intent,
    ...(page === 'research' ? {trialId} : page === 'mt5-backtest' ? {jobId} : {})};
  try {
    const next=await apiRequest<Result>('/ai/diagnose','POST',{symbol,timeframe,pageContext});
    if (current !== version) return;
    if (next?.disposition === 'HUMAN_REVIEW_ONLY') result.value=next;
    else error.value='当前页分析暂不可用，请稍后重试。';
  } catch {
    if (current === version) error.value='当前页分析暂不可用，请稍后重试。';
  } finally {
    if (current === version) busy.value=false;
  }
}
</script>
<style scoped>
.copilot-page {border:1px solid var(--border-color); border-radius:8px; padding:12px; margin-bottom:12px;}
.copilot-page p {margin:6px 0;}
.copilot-page button {border-radius:6px; padding:4px 10px;}
</style>
