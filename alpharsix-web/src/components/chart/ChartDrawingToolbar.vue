<template>
  <div class="drawing-tools" aria-label="本地图表绘图工具">
    <div class="drawing-actions">
      <el-button size="small" :type="mode === 'trend' ? 'primary' : 'default'"
        :aria-pressed="mode === 'trend'" :disabled="!canAdd" @click="toggle('trend')">趋势线</el-button>
      <el-button size="small" :type="mode === 'fib' ? 'primary' : 'default'"
        :aria-pressed="mode === 'fib'" :disabled="!canAdd" @click="toggle('fib')">斐波那契回撤</el-button>
      <el-button v-if="mode" size="small" @click="cancel()">取消 <span class="drawing-secondary">Esc</span></el-button>
      <el-button size="small" :disabled="!first && !drawings.length" @click="undo">撤销</el-button>
      <el-select v-if="drawings.length" v-model="selectedId" size="small" aria-label="选择已保存的图形" class="drawing-picker">
        <el-option v-for="(drawing, index) in drawings" :key="drawing.id" :value="drawing.id"
          :label="(drawing.kind === 'trend' ? '趋势线' : '斐波那契') + ' ' + (index + 1)" />
      </el-select>
      <el-button v-if="selected" size="small" plain @click="removeSelected">删除所选</el-button>
      <el-popover v-if="selected?.kind === 'fib'" trigger="click" placement="bottom" :width="210">
        <template #reference><el-button size="small" plain>回撤档位</el-button></template>
        <div class="fib-controls">
          <el-checkbox v-for="level in FIB_LEVELS" :key="level" :model-value="selected.levels.includes(level)"
            @change="setLevel(level, $event === true)">{{ fibLevelLabel(level) }}</el-checkbox>
        </div>
      </el-popover>
    </div>
    <span role="status" class="drawing-status">{{ status || (mode ? (first ? '已选第一点，点击主图选择第二点' : '点击主图选择第一点') : defaultStatus) }}</span>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { getActivePinia } from 'pinia';
import { apiRequest } from '@/api/client';
import { useAlpharsixStore } from '@/stores/alpharsixStore';
import {
  CHART_DRAWING_LIMIT, FIB_LEVELS, chartDrawingStorageKey, fibLevelLabel, loadChartDrawings, saveChartDrawings,
  validChartDrawingAnchors, validChartDrawingPoint, type ChartDrawing, type ChartDrawingPoint, type FibLevel,
} from '@/utils/chartDrawings';

const props = defineProps<{ symbol: string; timeframe: string; disabled?: boolean }>();
const emit = defineEmits<{ change: [ChartDrawing[]]; capture: [boolean] }>();
const drawings = ref<ChartDrawing[]>([]);
const mode = ref<ChartDrawing['kind'] | null>(null);
const first = ref<ChartDrawingPoint | null>(null);
const selectedId = ref('');
const status = ref('');
const syncNote = ref('');
let scopeVersion = 0;
let activeFetchCtrl: AbortController | null = null;
const activeStore = (() => {
  try { return getActivePinia() ? useAlpharsixStore() : null; } catch { return null; }
})();
const isApiOnline = computed(() => Boolean(activeStore?.apiOnline));
const selected = computed(() => drawings.value.find(drawing => drawing.id === selectedId.value));
const canAdd = computed(() => !props.disabled && chartDrawingStorageKey(props.symbol, props.timeframe) !== null
  && drawings.value.length < CHART_DRAWING_LIMIT);
const defaultStatus = computed(() => syncNote.value
  || (isApiOnline.value ? '绘图保存在当前品种与周期（支持服务端同步）' : '绘图仅保存在当前浏览器及品种、周期'));

function hasServerSync(): boolean {
  return Boolean(isApiOnline.value && chartDrawingStorageKey(props.symbol, props.timeframe) !== null);
}

function local(): Storage | null {
  try { return typeof window !== 'undefined' ? window.localStorage : null; } catch { return null; }
}

function cancel() {
  mode.value = null;
  first.value = null;
  status.value = '';
  emit('capture', false);
}
function toggle(next: ChartDrawing['kind']) {
  const old = mode.value;
  cancel();
  if (!canAdd.value || old === next) return;
  mode.value = next;
  emit('capture', true);
}
async function pushDrawingsToServer(symbol: string, timeframe: string, items: ChartDrawing[], seq: number) {
  try {
    const resp = await apiRequest<{ storageBackend?: string }>('/chart/drawings', 'PUT', {
      symbol,
      timeframe,
      drawings: items,
    });
    if (seq !== scopeVersion) return;
    syncNote.value = resp?.storageBackend === 'POSTGRESQL' ? '已同步至数据库' : '已同步至服务端';
  } catch (err: any) {
    if (seq !== scopeVersion) return;
    const code = Number(err?.status || 0);
    syncNote.value = (code === 401 || code === 403)
      ? '仅保存在本地（只读模式）'
      : '仅保存在本地（服务端暂不可用）';
  }
}
async function hydrateDrawingsFromServer(symbol: string, timeframe: string, localItems: ChartDrawing[], seq: number) {
  activeFetchCtrl?.abort();
  const ctrl = new AbortController();
  activeFetchCtrl = ctrl;
  try {
    const qs = new URLSearchParams({ symbol, timeframe }).toString();
    const resp = await apiRequest<{ drawings?: ChartDrawing[]; storageBackend?: string }>(
      `/chart/drawings?${qs}`, 'GET', undefined, undefined, ctrl.signal,
    );
    if (seq !== scopeVersion || ctrl.signal.aborted) return;
    const remote = Array.isArray(resp?.drawings) ? resp.drawings : [];
    if (remote.length > 0) {
      drawings.value = remote;
      saveChartDrawings(local(), symbol, timeframe, remote);
      if (!remote.some(d => d.id === selectedId.value)) selectedId.value = remote.at(-1)?.id ?? '';
      emit('change', remote);
      syncNote.value = resp?.storageBackend === 'POSTGRESQL' ? '已同步数据库' : '已同步服务端';
    } else if (localItems.length > 0) {
      await pushDrawingsToServer(symbol, timeframe, localItems, seq);
    } else {
      syncNote.value = resp?.storageBackend === 'POSTGRESQL' ? '数据库就绪' : '服务端就绪';
    }
  } catch {
    if (seq !== scopeVersion || ctrl.signal.aborted) return;
    syncNote.value = '';
  }
}
function update(next: ChartDrawing[]) {
  drawings.value = next;
  if (!next.some(drawing => drawing.id === selectedId.value)) selectedId.value = next.at(-1)?.id ?? '';
  status.value = saveChartDrawings(local(), props.symbol, props.timeframe, next) ? '' : '本次绘图未能写入浏览器存储';
  emit('change', next);
  if (hasServerSync()) {
    void pushDrawingsToServer(props.symbol, props.timeframe, next, scopeVersion);
  }
}
function addPoint(point: ChartDrawingPoint): boolean {
  const kind = mode.value;
  if (!kind || !canAdd.value) return false;
  if (!validChartDrawingPoint(point)) {
    status.value = '请点击主图有效的时间与价格位置';
    return false;
  }
  const anchor = { timeMs: point.timeMs, price: point.price };
  if (!first.value) {
    first.value = anchor;
    status.value = '';
    return true;
  }
  if (!validChartDrawingAnchors(kind, first.value, anchor)) {
    status.value = kind === 'fib' ? '回撤需要两个不同时间、不同价格的点' : '第二点不能与第一点重合';
    return false;
  }
  const id = (typeof crypto.randomUUID === 'function' ? crypto.randomUUID() : 'd-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2));
  const anchors = { id, from: first.value, to: anchor };
  const drawing: ChartDrawing = kind === 'fib' ? { ...anchors, kind, levels: [...FIB_LEVELS] } : { ...anchors, kind };
  cancel();
  selectedId.value = id;
  update([...drawings.value, drawing]);
  return true;
}
function undo() {
  if (first.value) {
    first.value = null;
    status.value = '';
  } else if (drawings.value.length) update(drawings.value.slice(0, -1));
}
function removeSelected() {
  if (selected.value) update(drawings.value.filter(drawing => drawing.id !== selectedId.value));
}
function setLevel(level: FibLevel, enabled: boolean) {
  if (selected.value?.kind !== 'fib') return;
  const current = selected.value;
  const next = new Set(current.levels);
  if (enabled) next.add(level); else next.delete(level);
  update(drawings.value.map(drawing => drawing.id === current.id
    ? { ...current, levels: FIB_LEVELS.filter(level => next.has(level)) } : drawing));
}
function onKeydown(event: KeyboardEvent) {
  if (event.key !== 'Escape' || !mode.value || event.defaultPrevented) return;
  cancel();
}
watch(() => [props.symbol, props.timeframe], () => {
  scopeVersion += 1;
  const seq = scopeVersion;
  cancel();
  const localItems = loadChartDrawings(local(), props.symbol, props.timeframe);
  drawings.value = localItems;
  selectedId.value = localItems.at(-1)?.id ?? '';
  syncNote.value = '';
  emit('change', localItems);
  if (hasServerSync()) {
    void hydrateDrawingsFromServer(props.symbol, props.timeframe, localItems, seq);
  }
}, { immediate: true });
watch(isApiOnline, (online, prev) => {
  if (online && !prev && hasServerSync()) {
    scopeVersion += 1;
    void hydrateDrawingsFromServer(props.symbol, props.timeframe, drawings.value, scopeVersion);
  } else if (!online) {
    activeFetchCtrl?.abort();
    syncNote.value = '';
  }
});
watch(() => props.disabled, disabled => { if (disabled && mode.value) cancel(); });
onMounted(() => window.addEventListener('keydown', onKeydown));
onUnmounted(() => {
  activeFetchCtrl?.abort();
  window.removeEventListener('keydown', onKeydown);
});
defineExpose({ addPoint, cancel });
</script>

<style scoped>
.drawing-tools { display: flex; align-items: center; justify-content: space-between; gap: 5px 10px; flex-wrap: wrap; min-width: 0; }
.drawing-actions { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.drawing-actions :deep(.el-button) { margin: 0; }
.drawing-picker { width: 118px; max-width: 100%; }
.drawing-status, .drawing-secondary { color: var(--text-tertiary); font-size: 11px; }
.fib-controls { display: grid; grid-template-columns: 1fr 1fr; }
</style>
