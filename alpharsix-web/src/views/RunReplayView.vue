<template>
  <section class="historical-replay">
    <h1>历史批次回放（只读）</h1>
    <p>批次：{{ runId }}。仅显示该次归档的抽样状态，不影响 LIVE 看板。</p>
    <RouterLink :to="{ name: 'dashboard' }">返回 LIVE 看板</RouterLink>
    <p v-if="loading" role="status">正在加载历史批次…</p>
    <p v-else-if="error" role="alert">{{ error }}</p>
    <template v-else-if="replay">
      <p v-if="!frame">此批次没有可回放的状态快照。</p>
      <template v-else>
        <label>
          快照 {{ frameIndex + 1 }} / {{ replay.frames.length }} · {{ formatUtc(frame.utcMs) }} UTC
          <input v-model.number="frameIndex" type="range" min="0" :max="replay.frames.length - 1" />
        </label>
        <table>
          <thead><tr><th>品种</th><th v-for="tf in TFS" :key="tf">{{ tfLabel(tf) }}</th></tr></thead>
          <tbody>
            <tr v-for="(snapshot, symbol) in frame.symbols" :key="symbol">
              <th>{{ symbol }}<br />{{ formatUtc(snapshot.utcMs) }} UTC</th>
              <td v-for="tf in TFS" :key="tf">{{ stateLabel(snapshot.states[tf]) }}</td>
            </tr>
          </tbody>
        </table>
      </template>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { ALPHARSIX_CN, DIR_CN, TFS, apiRequest, formatUtc, tfLabel } from '@/api/client';

type State = { alpharsix: string; dir: string };
type Frame = { utcMs: number; symbols: Record<string, { utcMs: number; states: Record<string, State | undefined> }> };
type Replay = { runId: string; frames: Frame[] };

const route = useRoute();
const runId = computed(() => String(route.params.runId ?? ''));
const replay = ref<Replay | null>(null);
const error = ref('');
const loading = ref(false);
const frameIndex = ref(0);
const frame = computed(() => replay.value?.frames[frameIndex.value]);

watch(runId, async (id, _previous, onCleanup) => {
  let stale = false;
  onCleanup(() => { stale = true; });
  replay.value = null;
  error.value = '';
  frameIndex.value = 0;
  loading.value = true;
  try {
    const data = await apiRequest<Replay>(`/runs/${encodeURIComponent(id)}/replay`);
    if (data.runId !== id || !Array.isArray(data.frames)) throw new Error('返回的回放归档批次不一致');
    if (!stale) replay.value = data;
  } catch (cause) {
    if (!stale) error.value = cause instanceof Error ? cause.message : '无法加载该历史批次';
  } finally {
    if (!stale) loading.value = false;
  }
}, { immediate: true });

function stateLabel(state?: State): string {
  if (!state) return '—';
  return `${ALPHARSIX_CN[state.alpharsix] ?? state.alpharsix} · ${DIR_CN[state.dir] ?? state.dir}`;
}
</script>

<style scoped>
.historical-replay { padding: 1rem; overflow-x: auto; }
label { display: block; margin-block: 1rem; }
input { display: block; width: min(100%, 40rem); }
table { border-collapse: collapse; width: 100%; text-align: left; }
th, td { padding: .75rem; border-bottom: 1px solid var(--el-border-color, #ccd); }
</style>
