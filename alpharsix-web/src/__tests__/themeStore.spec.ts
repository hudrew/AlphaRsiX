import { beforeEach, describe, expect, it } from 'vitest';
import { createPinia, setActivePinia } from 'pinia';
import { nextTick } from 'vue';
import { applyDomTheme, bootstrapTheme, useThemeStore } from '@/stores/themeStore';

describe('stores/themeStore', () => {
  beforeEach(() => {
    window.localStorage.clear();
    document.documentElement.dataset.theme = '';
    document.documentElement.classList.remove('dark');
    document.documentElement.style.colorScheme = '';
    setActivePinia(createPinia());
  });

  it('defaults to light theme and syncs DOM attributes on switch', async () => {
    const store = useThemeStore();
    expect(store.theme).toBe('light');
    expect(store.isDark).toBe(false);
    expect(store.chartCanvasDark).toBe(false);
    expect(document.documentElement.dataset.theme).toBe('light');
    expect(document.documentElement.classList.contains('dark')).toBe(false);

    store.toggleTheme();
    await nextTick();

    expect(store.theme).toBe('dark');
    expect(store.isDark).toBe(true);
    expect(store.chartCanvasDark).toBe(true);
    expect(document.documentElement.dataset.theme).toBe('dark');
    expect(document.documentElement.classList.contains('dark')).toBe(true);
    expect(document.documentElement.style.colorScheme).toBe('dark');
    expect(window.localStorage.getItem('mr_ui_theme_v2')).toBe('dark');
    expect(window.localStorage.getItem('mr_chart_canvas_dark_v2')).toBe('true');
  });

  it('allows toggling chart canvas theme independently of UI theme', async () => {
    const store = useThemeStore();
    store.setTheme('light');
    await nextTick();

    store.toggleChartCanvasDark();
    await nextTick();

    expect(store.theme).toBe('light');
    expect(store.chartCanvasDark).toBe(true);
    expect(window.localStorage.getItem('mr_chart_canvas_dark_v2')).toBe('true');
  });

  it('restores persisted theme and chart canvas preferences on bootstrap', () => {
    window.localStorage.setItem('mr_ui_theme_v2', 'dark');
    window.localStorage.setItem('mr_chart_canvas_dark_v2', 'false');

    bootstrapTheme();
    expect(document.documentElement.dataset.theme).toBe('dark');
    expect(document.documentElement.classList.contains('dark')).toBe(true);

    setActivePinia(createPinia());
    const store = useThemeStore();
    expect(store.theme).toBe('dark');
    expect(store.chartCanvasDark).toBe(false);

    applyDomTheme('light');
    expect(document.documentElement.classList.contains('dark')).toBe(false);
  });
});
