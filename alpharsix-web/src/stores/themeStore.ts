import { defineStore } from 'pinia';
import { ref, computed, watch } from 'vue';
import { reportClientIssue } from '@/utils/diagnostics';

export type UiTheme = 'dark' | 'light';

const THEME_KEY = 'mr_ui_theme_v2';
const CHART_DARK_KEY = 'mr_chart_canvas_dark_v2';

function readInitialTheme(): UiTheme {
  try {
    const saved = window.localStorage.getItem(THEME_KEY);
    if (saved === 'light' || saved === 'dark') return saved;
  } catch (err: unknown) {
    reportClientIssue('themeStore:readInitialTheme', err);
  }
  return 'light';
}

function readInitialChartDark(initialTheme: UiTheme): boolean {
  try {
    const saved = window.localStorage.getItem(CHART_DARK_KEY);
    if (saved === 'false') return false;
    if (saved === 'true') return true;
  } catch (err: unknown) {
    reportClientIssue('themeStore:readInitialChartDark', err);
  }
  return initialTheme === 'dark';
}

export function applyDomTheme(theme: UiTheme) {
  if (typeof document === 'undefined') return;
  const root = document.documentElement;
  root.dataset.theme = theme;
  root.classList.toggle('dark', theme === 'dark');
  root.style.colorScheme = theme;
}

export function bootstrapTheme() {
  applyDomTheme(readInitialTheme());
}

export const useThemeStore = defineStore('theme', () => {
  const initialTheme = readInitialTheme();
  const theme = ref<UiTheme>(initialTheme);
  const chartCanvasDark = ref<boolean>(readInitialChartDark(initialTheme));

  const isDark = computed(() => theme.value === 'dark');

  applyDomTheme(theme.value);

  watch(theme, (val) => {
    applyDomTheme(val);
    // Sync K-line chart canvas automatically with global theme switch
    chartCanvasDark.value = val === 'dark';
    try {
      window.localStorage.setItem(THEME_KEY, val);
    } catch (err: unknown) {
      reportClientIssue('themeStore:persistTheme', err);
    }
  });

  watch(chartCanvasDark, (val) => {
    try {
      window.localStorage.setItem(CHART_DARK_KEY, val ? 'true' : 'false');
    } catch (err: unknown) {
      reportClientIssue('themeStore:persistChartDark', err);
    }
  });

  function toggleTheme() {
    theme.value = theme.value === 'dark' ? 'light' : 'dark';
  }

  function setTheme(next: UiTheme) {
    theme.value = next;
  }

  function toggleChartCanvasDark() {
    chartCanvasDark.value = !chartCanvasDark.value;
  }

  return {
    theme,
    isDark,
    chartCanvasDark,
    toggleTheme,
    setTheme,
    toggleChartCanvasDark,
  };
});
