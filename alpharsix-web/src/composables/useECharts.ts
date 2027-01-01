import { onUnmounted, shallowRef, watch, type Ref, type WatchSource } from 'vue';
import * as echarts from '@/utils/echarts';
import { useThemeStore } from '@/stores/themeStore';
import { reportClientIssue } from '@/utils/diagnostics';

export interface UseEChartsOptions {
  /** Re-render callback invoked when dependencies or theme change. */
  onRender?: (chart: echarts.ECharts) => void;
  /** Additional reactive sources that trigger `onRender`. */
  watchSources?: WatchSource[];
  /** Watch theme changes automatically (default: true). */
  watchTheme?: boolean;
}

/**
 * Shared ECharts lifecycle composable:
 * lazily initializes on container ref, attaches rAF-throttled ResizeObserver,
 * tracks theme changes, and guarantees disposal on component unmount.
 */
export function useECharts(
  elRef: Ref<HTMLElement | null | undefined>,
  options: UseEChartsOptions = {}
) {
  const themeStore = useThemeStore();
  const instance = shallowRef<echarts.ECharts | null>(null);
  let observer: ResizeObserver | null = null;
  let resizeRafId: number | null = null;
  let windowResizeBound = false;
  let disposed = false;

  function scheduleResize(): void {
    if (disposed || !instance.value) return;
    if (typeof requestAnimationFrame === 'undefined') {
      instance.value.resize();
      return;
    }
    if (resizeRafId !== null) return;
    resizeRafId = requestAnimationFrame(() => {
      resizeRafId = null;
      if (!disposed) {
        instance.value?.resize();
      }
    });
  }

  function ensureChart(): echarts.ECharts | null {
    if (disposed || !elRef.value) return null;
    if (!instance.value) {
      const ch = echarts.init(elRef.value);
      instance.value = ch;
      if (typeof ResizeObserver !== 'undefined') {
        observer = new ResizeObserver(() => {
          scheduleResize();
        });
        observer.observe(elRef.value);
      } else if (typeof window !== 'undefined' && !windowResizeBound) {
        window.addEventListener('resize', scheduleResize);
        windowResizeBound = true;
      }
    }
    return instance.value;
  }

  function render(): void {
    const ch = ensureChart();
    if (ch && options.onRender) {
      options.onRender(ch);
    }
  }

  function resize(): void {
    scheduleResize();
  }

  function dispose(): void {
    if (resizeRafId !== null && typeof cancelAnimationFrame !== 'undefined') {
      cancelAnimationFrame(resizeRafId);
      resizeRafId = null;
    }
    observer?.disconnect();
    observer = null;
    if (windowResizeBound && typeof window !== 'undefined') {
      window.removeEventListener('resize', scheduleResize);
      windowResizeBound = false;
    }
    if (instance.value) {
      try {
        instance.value.dispose();
      } catch (err: unknown) {
        reportClientIssue('useECharts:dispose', err);
      }
      instance.value = null;
    }
  }

  if (options.watchTheme !== false && options.onRender) {
    watch([() => themeStore.theme, () => themeStore.chartCanvasDark], () => {
      if (instance.value) render();
    });
  }

  if (options.watchSources?.length && options.onRender) {
    watch(options.watchSources, () => {
      if (instance.value) render();
    });
  }

  onUnmounted(() => {
    disposed = true;
    dispose();
  });

  return {
    chart: instance,
    ensureChart,
    render,
    resize,
    dispose
  };
}
