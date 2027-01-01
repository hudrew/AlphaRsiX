import { onBeforeUnmount, ref } from 'vue';
import { usePolling } from '@/composables/usePolling';
import { reportClientIssue } from '@/utils/diagnostics';

export type SseConnectionState = 'sse' | 'polling' | 'error';

export interface UseSseStreamOptions {
  /** Custom SSE event names to subscribe to. */
  events: string[];
  /** Callback invoked when an SSE message arrives. */
  onMessage: (eventName: string, ev: MessageEvent) => void;
  /** Polling fallback invoked when SSE is unavailable or disconnected. */
  onPoll: () => Promise<void>;
  /** Fallback polling interval in ms (default: 5000). */
  pollIntervalMs?: number;
}

/**
 * Shared SSE connection lifecycle composable with automatic polling degradation.
 * Guarantees Fail-Closed connection state reporting (never shows green on error),
 * avoids premature fallback polling before connect(), and cleans up EventSource + timers on unmount.
 */
export function useSseStream(options: UseSseStreamOptions) {
  const sseConnected = ref(false);
  const connectionState = ref<SseConnectionState>('polling');
  const lastSyncAtUtcMs = ref<number | null>(null);
  const pollError = ref<string | null>(null);

  let eventSource: EventSource | null = null;

  const fallbackPolling = usePolling(
    async () => {
      if (sseConnected.value) return;
      await options.onPoll();
    },
    options.pollIntervalMs ?? 5000,
    {
      immediate: false,
      autoStart: false,
      preventOverlap: true,
      pauseWhenHidden: true,
      resumeImmediately: true,
      onError: (err) => {
        const msg = err instanceof Error ? err.message : String(err);
        markSyncError(msg);
        reportClientIssue('useSseStream:poll', err);
      }
    }
  );

  function close(): void {
    if (eventSource) {
      eventSource.close();
      eventSource = null;
    }
    sseConnected.value = false;
  }

  function disconnect(): void {
    close();
    fallbackPolling.stop();
  }

  function connect(url: string | null | undefined): void {
    close();
    if (!url) {
      fallbackPolling.stop();
      return;
    }
    if (typeof EventSource === 'undefined') {
      connectionState.value = pollError.value ? 'error' : 'polling';
      fallbackPolling.start();
      return;
    }
    try {
      const es = new EventSource(url);
      es.onopen = () => {
        sseConnected.value = true;
        pollError.value = null;
        connectionState.value = 'sse';
        lastSyncAtUtcMs.value = Date.now();
        fallbackPolling.stop();
      };
      for (const evtName of options.events) {
        es.addEventListener(evtName, (ev) => {
          options.onMessage(evtName, ev as MessageEvent);
        });
      }
      es.onerror = () => {
        sseConnected.value = false;
        connectionState.value = pollError.value ? 'error' : 'polling';
        fallbackPolling.start();
      };
      eventSource = es;
    } catch (err: unknown) {
      reportClientIssue('useSseStream:connect', err, { url });
      sseConnected.value = false;
      connectionState.value = 'polling';
      fallbackPolling.start();
    }
  }

  function markSyncSuccess(): void {
    pollError.value = null;
    lastSyncAtUtcMs.value = Date.now();
    connectionState.value = sseConnected.value ? 'sse' : 'polling';
  }

  function markSyncError(message: string): void {
    pollError.value = message;
    if (!sseConnected.value) {
      connectionState.value = 'error';
    }
  }

  onBeforeUnmount(() => {
    disconnect();
  });

  return {
    sseConnected,
    connectionState,
    lastSyncAtUtcMs,
    pollError,
    connect,
    disconnect,
    markSyncSuccess,
    markSyncError
  };
}
