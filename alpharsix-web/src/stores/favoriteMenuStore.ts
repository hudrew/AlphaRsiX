import { defineStore } from 'pinia';
import { computed, ref } from 'vue';
import { apiRequest } from '@/api/client';
import { flattenMenuLeaves, normalizeLegacyMenuKey, type FlattenedMenuItem } from '@/config/adminMenu';
import { getErrorMessage, reportClientIssue } from '@/utils/diagnostics';

export const FAVORITE_STORAGE_KEY = 'alpharsix_favorite_menus_v1';
export const MAX_FAVORITE_MENUS = 12;
export const FAV_SUBMENU_INDEX = 'domain-favorites';
export const FAV_MENU_PREFIX = 'fav:';

export const DEFAULT_FAVORITE_MENU_KEYS: readonly string[] = [
  '/chart',
  '/matrix',
  '/mt5-trading',
  '/alerts',
  '/mt5-backtest',
];

interface CachedFavoriteState {
  configured: boolean;
  keys: string[];
}

export interface UiPreferencesPayload {
  saved?: boolean;
  configured?: boolean;
  favoriteMenus?: string[];
  updatedAtUtc?: string;
  fileName?: string;
}

export interface SaveFavoritesResult {
  savedToServer: boolean;
  error?: string;
}

const configurableLeafMap = new Map<string, FlattenedMenuItem>(
  flattenMenuLeaves()
    .filter((leaf) => !leaf.pinned && leaf.key !== '/dashboard')
    .map((leaf) => [leaf.key, leaf])
);

export function toFavMenuIndex(leafKey: string): string {
  return `${FAV_MENU_PREFIX}${leafKey}`;
}

export function fromFavMenuIndex(index: string): string | null {
  if (!index.startsWith(FAV_MENU_PREFIX + '/')) {
    return null;
  }
  return index.slice(FAV_MENU_PREFIX.length);
}

export function sanitizeFavoriteKeys(rawKeys: unknown): string[] {
  if (!Array.isArray(rawKeys)) return [];
  const out: string[] = [];
  const seen = new Set<string>();
  for (const item of rawKeys) {
    if (typeof item !== 'string') continue;
    const raw = item.trim();
    if (!raw) continue;
    const canonical = configurableLeafMap.has(raw) ? raw : normalizeLegacyMenuKey(raw);
    if (!canonical || seen.has(canonical) || !configurableLeafMap.has(canonical)) continue;
    seen.add(canonical);
    out.push(canonical);
    if (out.length >= MAX_FAVORITE_MENUS) break;
  }
  return out;
}

function readCachedFavorites(): CachedFavoriteState {
  try {
    const raw = window.localStorage.getItem(FAVORITE_STORAGE_KEY);
    if (!raw) {
      return { configured: false, keys: sanitizeFavoriteKeys(DEFAULT_FAVORITE_MENU_KEYS) };
    }
    const parsed = JSON.parse(raw);
    if (Array.isArray(parsed)) {
      return { configured: true, keys: sanitizeFavoriteKeys(parsed) };
    }
    if (parsed && typeof parsed === 'object' && Array.isArray(parsed.keys)) {
      const configured = Boolean(parsed.configured);
      return {
        configured,
        keys: configured
          ? sanitizeFavoriteKeys(parsed.keys)
          : sanitizeFavoriteKeys(DEFAULT_FAVORITE_MENU_KEYS),
      };
    }
  } catch (err: unknown) {
    reportClientIssue('favoriteMenuStore:readCachedFavorites', err);
  }
  return { configured: false, keys: sanitizeFavoriteKeys(DEFAULT_FAVORITE_MENU_KEYS) };
}

function writeCachedFavorites(keys: string[], configured = true): void {
  try {
    const payload: CachedFavoriteState = { configured, keys };
    window.localStorage.setItem(FAVORITE_STORAGE_KEY, JSON.stringify(payload));
  } catch (err: unknown) {
    reportClientIssue('favoriteMenuStore:writeCachedFavorites', err);
  }
}

export const useFavoriteMenuStore = defineStore('favoriteMenu', () => {
  const initial = readCachedFavorites();
  const favoriteKeys = ref<string[]>(initial.keys);
  const configured = ref<boolean>(initial.configured);
  const loadedFromServer = ref<boolean>(false);
  const loading = ref<boolean>(false);
  const saving = ref<boolean>(false);
  const updatedAtUtc = ref<string>('');
  const dialogOpen = ref<boolean>(false);

  const favoriteKeySet = computed(() => new Set(favoriteKeys.value));
  const favoriteLeaves = computed<FlattenedMenuItem[]>(() =>
    favoriteKeys.value
      .map((key) => configurableLeafMap.get(key))
      .filter((leaf): leaf is FlattenedMenuItem => Boolean(leaf))
  );

  function isFavorite(key: string): boolean {
    return favoriteKeySet.value.has(key);
  }

  function openDialog(): void {
    dialogOpen.value = true;
  }

  function closeDialog(): void {
    dialogOpen.value = false;
  }

  function applyLocal(nextKeys: string[], markConfigured = true): string[] {
    const sanitized = sanitizeFavoriteKeys(nextKeys);
    favoriteKeys.value = sanitized;
    configured.value = markConfigured;
    writeCachedFavorites(sanitized, markConfigured);
    return sanitized;
  }

  function addFavorite(key: string): boolean {
    if (!configurableLeafMap.has(key) || favoriteKeySet.value.has(key)) return false;
    if (favoriteKeys.value.length >= MAX_FAVORITE_MENUS) return false;
    applyLocal([...favoriteKeys.value, key], true);
    return true;
  }

  function removeFavorite(key: string): void {
    if (!favoriteKeySet.value.has(key)) return;
    applyLocal(favoriteKeys.value.filter((k) => k !== key), true);
  }

  function moveFavorite(fromIndex: number, toIndex: number): void {
    const list = [...favoriteKeys.value];
    if (
      fromIndex < 0 ||
      toIndex < 0 ||
      fromIndex >= list.length ||
      toIndex >= list.length ||
      fromIndex === toIndex
    ) {
      return;
    }
    const [moved] = list.splice(fromIndex, 1);
    list.splice(toIndex, 0, moved);
    applyLocal(list, true);
  }

  function resetToDefaults(): void {
    applyLocal([...DEFAULT_FAVORITE_MENU_KEYS], true);
  }

  async function loadFromServer(): Promise<boolean> {
    loading.value = true;
    try {
      const res = await apiRequest<UiPreferencesPayload>('/ui/preferences');
      loadedFromServer.value = true;
      if (res?.configured) {
        applyLocal(res.favoriteMenus || [], true);
        updatedAtUtc.value = res.updatedAtUtc || '';
      }
      return true;
    } catch {
      return false;
    } finally {
      loading.value = false;
    }
  }

  async function saveFavorites(nextKeys: string[]): Promise<SaveFavoritesResult> {
    const sanitized = applyLocal(nextKeys, true);
    saving.value = true;
    try {
      const res = await apiRequest<UiPreferencesPayload>('/ui/preferences', 'PUT', {
        favoriteMenus: sanitized,
      });
      loadedFromServer.value = true;
      if (Array.isArray(res?.favoriteMenus)) {
        applyLocal(res.favoriteMenus, true);
      }
      updatedAtUtc.value = res?.updatedAtUtc || '';
      return { savedToServer: true };
    } catch (err: unknown) {
      return {
        savedToServer: false,
        error: getErrorMessage(err, '同步后端失败'),
      };
    } finally {
      saving.value = false;
    }
  }

  return {
    favoriteKeys,
    favoriteLeaves,
    configured,
    loadedFromServer,
    loading,
    saving,
    updatedAtUtc,
    dialogOpen,
    isFavorite,
    openDialog,
    closeDialog,
    addFavorite,
    removeFavorite,
    moveFavorite,
    resetToDefaults,
    loadFromServer,
    saveFavorites,
  };
});
