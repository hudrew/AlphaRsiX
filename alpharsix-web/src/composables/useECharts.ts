import { onUnmounted, shallowRef, watch, type Ref, type WatchSource } from 'vue';
import * as echarts from '@/utils/echarts';
import { useThemeStore } from '@/stores/themeStore';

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
 * lazily initializes on container ref, attaches ResizeObserver, tracks theme changes,
 * and guarantees disposal on component unmount.
 */
export function useECharts(
  elRef: Ref<HTMLElement | null | undefined>,
  options: UseEChartsOptions = {}
) {
  const themeStore = useThemeStore();
  const instance = shallowRef<echarts.ECharts | null>(null);
  let observer: ResizeObserver | null = null;
  let disposed = false;

  function ensureChart(): echarts.ECharts | null {
    if (disposed || !elRef.value) return null;
    if (!instance.value) {
      const ch = echarts.init(elRef.value);
      instance.value = ch;
      if (typeof ResizeObserver !== 'undefined') {
        observer = new ResizeObserver(() => {
          if (!disposed) ch.resize();
        });
        observer.observe(elRef.value);
      }
    }
    return instance.value;
  }

  function render() {
    const ch = ensureChart();
    if (ch && options.onRender) {
      options.onRender(ch);
    }
  }

  function resize() {
    if (!disposed) instance.value?.resize();
  }

  function dispose() {
    observer?.disconnect();
    observer = null;
    if (instance.value) {
      try {
        instance.value.dispose();
      } catch {
        // ignore disposal errors on detached nodes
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
