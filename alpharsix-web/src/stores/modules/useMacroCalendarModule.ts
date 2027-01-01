import { ref, computed, type Ref } from 'vue';
import { apiRequest } from '@/api/client';
import type { CalendarEvent, CalendarMeta, MacroContext, SessionBriefing } from '@/types/alpharsix';
import { reportClientIssue } from '@/utils/diagnostics';

export function createMacroCalendarModule(apiOnline: Ref<boolean>) {
  const calendarEvents = ref<CalendarEvent[]>([]);
  const calendarMeta = ref<CalendarMeta | null>(null);

  const macroContext = ref<MacroContext | null>(null);
  const macroLoading = ref(false);
  const macroRefreshFailed = ref(false);
  let macroFetchedAtMs = 0;
  const latestBriefing = ref<SessionBriefing | null>(null);

  const imminent24hGoldCount = computed(() => {
    const now = Date.now();
    return calendarEvents.value.filter(
      (e) =>
        Array.isArray(e.affectedSymbols) &&
        e.affectedSymbols.includes('XAUUSD') &&
        String(e.importance).toUpperCase() === 'HIGH' &&
        e.eventUtcMs >= now - 1800_000 &&
        e.eventUtcMs <= now + 86_400_000
    ).length;
  });

  const upcomingGoldEvents = computed(() => {
    const now = Date.now();
    return calendarEvents.value
      .filter(
        (e) =>
          Array.isArray(e.affectedSymbols) &&
          e.affectedSymbols.includes('XAUUSD') &&
          e.eventUtcMs >= now - 3600_000
      )
      .sort((a, b) => a.eventUtcMs - b.eventUtcMs);
  });

  const nextMajorGoldEvent = computed<CalendarEvent | null>(() => {
    const high = upcomingGoldEvents.value.find((e) => String(e.importance).toUpperCase() === 'HIGH');
    return high || upcomingGoldEvents.value[0] || null;
  });

  let calendarRead = 0;
  async function refreshCalendarEvents() {
    if (!apiOnline.value) return;
    const request = ++calendarRead;
    try {
      const res = await apiRequest('/calendar/events');
      if (request !== calendarRead) return;
      calendarEvents.value = res.events || [];
      calendarMeta.value = {
        csvPath: res.csvPath,
        blackoutBeforeSec: res.blackoutBeforeSec,
        blackoutAfterSec: res.blackoutAfterSec,
        upcomingHighGoldCount: res.upcomingHighGoldCount,
        imminent24hGoldCount: res.imminent24hGoldCount
      };
    } catch (err: unknown) {
      reportClientIssue('useMacroCalendarModule:refreshCalendarEvents', err);
    }
  }

  async function refreshMacroContext(force = false) {
    if (macroLoading.value || (!force && macroContext.value && Date.now() - macroFetchedAtMs < 60_000)) {
      return macroContext.value;
    }
    macroLoading.value = true;
    try {
      macroContext.value = await apiRequest(force ? '/macro/refresh' : '/macro/context', force ? 'POST' : 'GET');
      macroFetchedAtMs = Date.now();
      macroRefreshFailed.value = false;
    } catch {
      macroRefreshFailed.value = true;
    } finally {
      macroLoading.value = false;
    }
    return macroContext.value;
  }

  async function refreshLatestBriefing() {
    try {
      const res = await apiRequest('/briefings');
      const list = Array.isArray(res?.briefings) ? res.briefings : [];
      latestBriefing.value = list[0] || null;
    } catch {
      // Non-blocking
    }
  }

  return {
    calendarEvents,
    calendarMeta,
    imminent24hGoldCount,
    upcomingGoldEvents,
    nextMajorGoldEvent,
    macroContext,
    macroLoading,
    macroRefreshFailed,
    latestBriefing,
    refreshCalendarEvents,
    refreshMacroContext,
    refreshLatestBriefing
  };
}
