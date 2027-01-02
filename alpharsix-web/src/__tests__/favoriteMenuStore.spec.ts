import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import {
  DEFAULT_FAVORITE_MENU_KEYS,
  FAVORITE_STORAGE_KEY,
  MAX_FAVORITE_MENUS,
  fromFavMenuIndex,
  sanitizeFavoriteKeys,
  toFavMenuIndex,
  useFavoriteMenuStore,
} from '@/stores/favoriteMenuStore';
import { flattenMenuLeaves } from '@/config/adminMenu';

describe('stores/favoriteMenuStore', () => {
  const originalFetch = globalThis.fetch;

  beforeEach(() => {
    window.localStorage.clear();
    setActivePinia(createPinia());
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
    vi.restoreAllMocks();
  });

  it('initializes with 5 recommended defaults and resolves menu leaves', () => {
    const store = useFavoriteMenuStore();
    expect(store.configured).toBe(false);
    expect(store.favoriteKeys).toEqual([...DEFAULT_FAVORITE_MENU_KEYS]);
    expect(store.favoriteLeaves).toHaveLength(5);
    expect(store.favoriteLeaves.map((l) => l.label)).toEqual([
      'K 线复盘',
      '状态矩阵',
      '实盘终端',
      '预警中心',
      '策略回测',
    ]);
  });

  it('sanitizes stale keys, excludes dashboard, deduplicates, and caps at 12 items', () => {
    const allConfigurable = flattenMenuLeaves()
      .filter((l) => !l.pinned && l.key !== '/dashboard')
      .map((l) => l.key);

    const sanitized = sanitizeFavoriteKeys([
      '/dashboard',
      '/non-existent?tab=foo',
      allConfigurable[0],
      allConfigurable[0],
      ...allConfigurable.slice(1, 20),
    ]);

    expect(sanitized).toHaveLength(MAX_FAVORITE_MENUS);
    expect(sanitized).not.toContain('/dashboard');
    expect(sanitized).not.toContain('/non-existent?tab=foo');
    expect(new Set(sanitized).size).toBe(MAX_FAVORITE_MENUS);
  });

  it('supports add, remove, reorder, reset, and virtual fav: index helpers', () => {
    expect(toFavMenuIndex('/chart')).toBe('fav:/chart');
    expect(fromFavMenuIndex('fav:/chart')).toBe('/chart');
    expect(fromFavMenuIndex('fav:__config__')).toBeNull();
    expect(fromFavMenuIndex('/chart')).toBeNull();

    const store = useFavoriteMenuStore();
    expect(store.addFavorite('/chart')).toBe(false);
    expect(store.addFavorite('/dashboard')).toBe(false);
    expect(store.addFavorite('/intel?tab=briefing')).toBe(true);
    expect(store.favoriteKeys).toContain('/intel?tab=briefing');

    store.moveFavorite(0, 2);
    expect(store.favoriteKeys[2]).toBe('/chart');

    store.removeFavorite('/chart');
    expect(store.isFavorite('/chart')).toBe(false);

    store.resetToDefaults();
    expect(store.favoriteKeys).toEqual([...DEFAULT_FAVORITE_MENU_KEYS]);
  });

  it('hydrates from backend YAML when configured and keeps defaults when unconfigured', async () => {
    const fetchMock = vi.fn().mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          code: 0,
          message: 'ok',
          timestamp: Date.now(),
          data: { configured: false, favoriteMenus: [] },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    globalThis.fetch = fetchMock as any;

    const store = useFavoriteMenuStore();
    expect(await store.loadFromServer()).toBe(true);
    expect(store.favoriteKeys).toEqual([...DEFAULT_FAVORITE_MENU_KEYS]);

    fetchMock.mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          code: 0,
          message: 'ok',
          timestamp: Date.now(),
          data: {
            configured: true,
            favoriteMenus: ['/indicators?tab=radar', '/removed-old-page', '/chart'],
            updatedAtUtc: '2026-12-16T08:00:00Z',
          },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    expect(await store.loadFromServer()).toBe(true);
    expect(store.favoriteKeys).toEqual(['/indicators?tab=radar', '/chart']);
    expect(store.updatedAtUtc).toBe('2026-12-16T08:00:00Z');
    expect(JSON.parse(window.localStorage.getItem(FAVORITE_STORAGE_KEY) || '{}')).toEqual({
      configured: true,
      keys: ['/indicators?tab=radar', '/chart'],
    });

    // Legacy server keys normalize cleanly to canonical leaf keys
    fetchMock.mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          code: 0,
          message: 'ok',
          timestamp: Date.now(),
          data: {
            configured: true,
            favoriteMenus: ['/mt5-trading?tab=control', '/alerts?tab=history', '/indicators?tab=radar'],
          },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    expect(await store.loadFromServer()).toBe(true);
    expect(store.favoriteKeys).toEqual(['/mt5-trading', '/alerts', '/indicators?tab=radar']);

    // Respect intentional empty list once configured on server
    fetchMock.mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          code: 0,
          message: 'ok',
          timestamp: Date.now(),
          data: { configured: true, favoriteMenus: [] },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    expect(await store.loadFromServer()).toBe(true);
    expect(store.favoriteKeys).toEqual([]);
  });

  it('persists favorites via PUT /api/ui/preferences and falls back to local cache on error', async () => {
    const fetchMock = vi.fn().mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          code: 0,
          message: 'ok',
          timestamp: Date.now(),
          data: {
            saved: true,
            configured: true,
            favoriteMenus: ['/chart', '/alerts?tab=history'],
            updatedAtUtc: '2026-12-16T08:15:00Z',
          },
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    globalThis.fetch = fetchMock as any;

    const store = useFavoriteMenuStore();
    const okRes = await store.saveFavorites(['/chart', '/dashboard', '/alerts?tab=history', '/chart']);
    expect(okRes).toEqual({ savedToServer: true });
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/ui/preferences',
      expect.objectContaining({
        method: 'PUT',
        body: JSON.stringify({ favoriteMenus: ['/chart', '/alerts'] }),
      })
    );
    expect(store.favoriteKeys).toEqual(['/chart', '/alerts']);

    fetchMock.mockRejectedValueOnce(new Error('Network offline'));
    const errRes = await store.saveFavorites(['/matrix?tab=matrix']);
    expect(errRes.savedToServer).toBe(false);
    expect(errRes.error).toContain('Network offline');
    expect(store.favoriteKeys).toEqual(['/matrix']);
  });
});
