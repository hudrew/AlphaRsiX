import { ref, watch, type ComputedRef, type Ref } from 'vue';
import { ElMessage } from 'element-plus';
import { apiRequest } from '@/api/client';
import { toChartErrorMessage, type ChartNoteRecord } from '@/components/chart/chartTypes';
import { createLatestRequestGuard } from '@/composables/latestRequest';

// ECharts custom tooltip formatters return HTML. Keep review-note text out
// of the HTML markup, including the marker name used by default tooltips.
export function escapeChartNoteText(value: unknown): string {
  const text = typeof value === 'string' ? value : '';
  return text
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

export interface UseChartNotesOptions {
  apiOnline: () => boolean;
  symbol: () => string;
  timeframe: () => string;
  noteScope: ComputedRef<string>;
  chartBatchCurrent: ComputedRef<boolean>;
  anchorBar: () => { t: number; c: number } | null;
  onChanged: () => void;
}

export function useChartNotes(options: UseChartNotesOptions) {
  const notesDrawerOpen = ref(false);
  const chartNotes: Ref<ChartNoteRecord[]> = ref([]);
  const newNoteTag = ref('复盘笔记');
  const newNoteContent = ref('');
  const savingNote = ref(false);
  const noteRequests = createLatestRequestGuard();

  function beginNoteRequest() {
    const key = options.noteScope.value;
    const current = noteRequests.begin();
    return () => current() && key === options.noteScope.value;
  }

  async function loadChartNotes() {
    const sym = options.symbol();
    if (!options.apiOnline() || !sym || savingNote.value) return;
    const current = beginNoteRequest();
    try {
      const res = await apiRequest(
        `/chart/notes?symbol=${encodeURIComponent(sym)}&timeframe=${encodeURIComponent(options.timeframe())}`
      ) as { notes?: ChartNoteRecord[] } | null;
      if (!current()) return;
      chartNotes.value = Array.isArray(res?.notes) ? res.notes : [];
      options.onChanged();
    } catch {
      if (current()) chartNotes.value = [];
    }
  }

  function openNotesDrawer() {
    notesDrawerOpen.value = true;
    void loadChartNotes();
  }

  async function submitChartNote() {
    const anchor = options.anchorBar();
    if (!newNoteContent.value.trim() || !anchor || !options.chartBatchCurrent.value || savingNote.value) return;
    const current = beginNoteRequest();
    savingNote.value = true;
    try {
      const res = await apiRequest('/chart/notes', 'POST', {
        symbol: options.symbol(),
        timeframe: options.timeframe(),
        barUtcMs: anchor.t,
        price: anchor.c,
        tag: newNoteTag.value,
        content: newNoteContent.value.trim()
      }) as { notes?: ChartNoteRecord[] } | null;
      if (!current()) return;
      chartNotes.value = Array.isArray(res?.notes) ? res.notes : chartNotes.value;
      newNoteContent.value = '';
      options.onChanged();
      ElMessage.success('复盘标注已保存并钉在主图 K 线上');
    } catch (e: unknown) {
      if (current()) ElMessage.error(toChartErrorMessage(e, '保存失败'));
    } finally {
      if (current()) savingNote.value = false;
    }
  }

  async function deleteChartNote(id: string) {
    if (savingNote.value) return;
    const current = beginNoteRequest();
    savingNote.value = true;
    try {
      await apiRequest(`/chart/notes/${encodeURIComponent(id)}`, 'DELETE');
      if (!current()) return;
      chartNotes.value = chartNotes.value.filter((n) => n.id !== id);
      options.onChanged();
    } catch (e: unknown) {
      if (current()) ElMessage.error(toChartErrorMessage(e, '删除失败'));
    } finally {
      if (current()) savingNote.value = false;
    }
  }

  function invalidateNoteRequests() {
    noteRequests.invalidate();
  }

  watch(options.noteScope, () => {
    noteRequests.invalidate();
    chartNotes.value = [];
    savingNote.value = false;
    newNoteContent.value = '';
    void loadChartNotes();
  });

  return {
    notesDrawerOpen,
    chartNotes,
    newNoteTag,
    newNoteContent,
    savingNote,
    loadChartNotes,
    openNotesDrawer,
    submitChartNote,
    deleteChartNote,
    invalidateNoteRequests
  };
}
