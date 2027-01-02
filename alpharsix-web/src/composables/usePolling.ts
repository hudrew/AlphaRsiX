import { onActivated, onDeactivated, onMounted, onUnmounted, ref } from 'vue';
import { reportClientIssue } from '@/utils/diagnostics';

export interface UsePollingOptions {
  /** Execute callback immediately on mount (default: true). */
  immediate?: boolean;
  /** Start interval automatically on mount (default: true). Set false for manual start (e.g. SSE fallback). */
  autoStart?: boolean;
  /** Skip tick while previous async invocation is still running (default: true). */
  preventOverlap?: boolean;
  /** Skip polling ticks while browser tab is hidden (default: true). */
  pauseWhenHidden?: boolean;
  /** Trigger one catch-up tick when browser tab becomes visible again (default: false). */
  resumeImmediately?: boolean;
  /** Optional error callback invoked when the polling task throws. */
  onError?: (err: unknown) => void;
}

/**
 * Shared interval polling composable with overlap protection, Page Visibility pausing,
 * structured error handling, and automatic unmount cleanup.
 */
export function usePolling(
  task: () => unknown | Promise<unknown>,
  intervalMs: number,
  options: UsePollingOptions = {}
) {
  const {
    immediate = true,
    autoStart = true,
    preventOverlap = true,
    pauseWhenHidden = true,
    resumeImmediately = false,
    onError
  } = options;

  const running = ref(false);
  const lastError = ref<string | null>(null);
  let timer: number | null = null;
  let active = false;
  let pausedByDeactivate = false;
  let visibilityBound = false;

  function isHidden(): boolean {
    return (
      pauseWhenHidden &&
      typeof document !== 'undefined' &&
      document.visibilityState === 'hidden'
    );
  }

  async function runOnce(): Promise<void> {
    if (preventOverlap && running.value) return;
    running.value = true;
    try {
      await task();
      lastError.value = null;
    } catch (err: unknown) {
      lastError.value = err instanceof Error ? err.message : String(err);
      if (onError) {
        onError(err);
      } else {
        reportClientIssue('usePolling', err);
      }
    } finally {
      running.value = false;
    }
  }

  function onVisibilityChange(): void {
    if (!active || !resumeImmediately) return;
    if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
      void runOnce();
    }
  }

  function start(): void {
    stop();
    active = true;
    if (typeof document !== 'undefined' && pauseWhenHidden && !visibilityBound) {
      document.addEventListener('visibilitychange', onVisibilityChange);
      visibilityBound = true;
    }
    if (intervalMs > 0) {
      timer = window.setInterval(() => {
        if (active && !isHidden()) {
          void runOnce();
        }
      }, intervalMs);
    }
  }

  function stop(): void {
    active = false;
    if (timer !== null) {
      window.clearInterval(timer);
      timer = null;
    }
    if (typeof document !== 'undefined' && visibilityBound) {
      document.removeEventListener('visibilitychange', onVisibilityChange);
      visibilityBound = false;
    }
  }

  onMounted(() => {
    if (immediate) void runOnce();
    if (autoStart) start();
  });

  onActivated(() => {
    if (!pausedByDeactivate) return;
    pausedByDeactivate = false;
    start();
    if (resumeImmediately) void runOnce();
  });

  onDeactivated(() => {
    if (!active) return;
    pausedByDeactivate = true;
    stop();
  });

  onUnmounted(() => {
    pausedByDeactivate = false;
    stop();
  });

  return {
    running,
    lastError,
    runOnce,
    start,
    stop
  };
}
