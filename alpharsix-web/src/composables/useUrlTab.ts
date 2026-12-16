import { ref, watch, type Ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';

/**
 * Bidirectional sync between a view's active tab/sub-view and `route.query.tab`.
 * Allows 3-level sidebar menus, browser history, bookmarks, and in-page switches
 * to stay seamlessly synchronized without changing the 18 primary route paths.
 */
export function useUrlTab<T extends string>(
  validTabs: readonly T[],
  defaultTab: T,
  onTabEnter?: (tab: T) => void
) {
  const route = useRoute();
  const router = useRouter();

  const normalize = (raw: unknown): T => {
    const val = Array.isArray(raw) ? raw[0] : raw;
    if (typeof val === 'string' && (validTabs as readonly string[]).includes(val)) {
      return val as T;
    }
    return defaultTab;
  };

  const activeTab = ref(normalize(route.query.tab)) as Ref<T>;

  watch(
    () => route.query.tab,
    (raw) => {
      const next = normalize(raw);
      if (activeTab.value !== next) {
        activeTab.value = next;
      }
      onTabEnter?.(next);
    }
  );

  watch(activeTab, (next) => {
    const current = Array.isArray(route.query.tab) ? route.query.tab[0] : route.query.tab;
    if (current !== next) {
      void router.replace({
        path: route.path,
        query: { ...route.query, tab: next }
      });
    }
    onTabEnter?.(next);
  });

  function setTab(next: T) {
    activeTab.value = next;
  }

  return { activeTab, setTab };
}
