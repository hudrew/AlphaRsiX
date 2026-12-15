import { onMounted, onUnmounted, ref } from 'vue';

export interface UsePollingOptions {
  /** Execute callback immediately on mount (default: true). */
  immediate?: boolean;
  /** Skip tick while previous async invocation is still running (default: true). */
  preventOverlap?: boolean;
}

/**
 * Shared interval polling composable with overlap protection and automatic unmount cleanup.
 */
export function usePolling(
  task: () => unknown | Promise<unknown>,
  intervalMs: number,
  options: UsePollingOptions = {}
) {
  const { immediate = true, preventOverlap = true } = options;
  const running = ref(false);
  let timer: number | null = null;
  let active = false;

  async function runOnce() {
    if (preventOverlap && running.value) return;
    running.value = true;
    try {
      await task();
    } finally {
      running.value = false;
    }
  }

  function start() {
    stop();
    active = true;
    if (intervalMs > 0) {
      timer = window.setInterval(() => {
        if (active) void runOnce();
      }, intervalMs);
    }
  }

  function stop() {
    active = false;
    if (timer !== null) {
      window.clearInterval(timer);
      timer = null;
    }
  }

  onMounted(() => {
    if (immediate) void runOnce();
    start();
  });

  onUnmounted(stop);

  return {
    running,
    runOnce,
    start,
    stop
  };
}
