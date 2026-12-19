import { ref, onUnmounted } from 'vue';

export interface SplitPaneOptions {
  storageKey: string;
  defaultLeftWidth?: number;
  minLeftWidth?: number;
  maxLeftWidth?: number;
  defaultBottomHeight?: number;
  minBottomHeight?: number;
  maxBottomHeight?: number;
}

function readNum(key: string, fallback: number, min: number, max: number): number {
  try {
    const raw = window.localStorage.getItem(key);
    if (raw === null) return fallback;
    const n = Number(raw);
    if (!Number.isFinite(n)) return fallback;
    return Math.min(max, Math.max(min, n));
  } catch {
    return fallback;
  }
}

function writeVal(key: string, value: string): void {
  try {
    window.localStorage.setItem(key, value);
  } catch {
    // ignore storage errors in restricted environments
  }
}

function readBool(key: string, fallback: boolean): boolean {
  try {
    const raw = window.localStorage.getItem(key);
    if (raw === null) return fallback;
    return raw === 'true';
  } catch {
    return fallback;
  }
}

export function useSplitPane(options: SplitPaneOptions) {
  const minLeft = options.minLeftWidth ?? 210;
  const maxLeft = options.maxLeftWidth ?? 460;
  const minBottom = options.minBottomHeight ?? 150;
  const maxBottom = options.maxBottomHeight ?? 540;

  const leftWidth = ref(
    readNum(`${options.storageKey}:leftW`, options.defaultLeftWidth ?? 280, minLeft, maxLeft)
  );
  const bottomHeight = ref(
    readNum(`${options.storageKey}:bottomH`, options.defaultBottomHeight ?? 290, minBottom, maxBottom)
  );
  const leftCollapsed = ref(readBool(`${options.storageKey}:leftCollapsed`, false));
  const bottomCollapsed = ref(readBool(`${options.storageKey}:bottomCollapsed`, false));
  const bottomMaximized = ref(false);
  const dragging = ref<'left' | 'bottom' | null>(null);

  let cleanupDrag: (() => void) | null = null;

  function stopDrag() {
    if (cleanupDrag) {
      cleanupDrag();
      cleanupDrag = null;
    }
    dragging.value = null;
  }

  function startLeftResize(ev: MouseEvent) {
    if (leftCollapsed.value) return;
    ev.preventDefault();
    stopDrag();
    dragging.value = 'left';
    const startX = ev.clientX;
    const startW = leftWidth.value;

    const onMove = (e: MouseEvent) => {
      const next = Math.min(maxLeft, Math.max(minLeft, startW + (e.clientX - startX)));
      leftWidth.value = Math.round(next);
    };
    const onUp = () => {
      writeVal(`${options.storageKey}:leftW`, String(leftWidth.value));
      stopDrag();
    };

    window.addEventListener('mousemove', onMove);
    window.addEventListener('mouseup', onUp);
    cleanupDrag = () => {
      window.removeEventListener('mousemove', onMove);
      window.removeEventListener('mouseup', onUp);
    };
  }

  function startBottomResize(ev: MouseEvent) {
    if (bottomCollapsed.value || bottomMaximized.value) return;
    ev.preventDefault();
    stopDrag();
    dragging.value = 'bottom';
    const startY = ev.clientY;
    const startH = bottomHeight.value;

    const onMove = (e: MouseEvent) => {
      const next = Math.min(maxBottom, Math.max(minBottom, startH + (startY - e.clientY)));
      bottomHeight.value = Math.round(next);
    };
    const onUp = () => {
      writeVal(`${options.storageKey}:bottomH`, String(bottomHeight.value));
      stopDrag();
    };

    window.addEventListener('mousemove', onMove);
    window.addEventListener('mouseup', onUp);
    cleanupDrag = () => {
      window.removeEventListener('mousemove', onMove);
      window.removeEventListener('mouseup', onUp);
    };
  }

  function toggleLeftCollapsed() {
    leftCollapsed.value = !leftCollapsed.value;
    writeVal(`${options.storageKey}:leftCollapsed`, String(leftCollapsed.value));
  }

  function toggleBottomCollapsed() {
    bottomCollapsed.value = !bottomCollapsed.value;
    if (bottomCollapsed.value) bottomMaximized.value = false;
    writeVal(`${options.storageKey}:bottomCollapsed`, String(bottomCollapsed.value));
  }

  function toggleBottomMaximized() {
    if (bottomCollapsed.value) {
      bottomCollapsed.value = false;
      writeVal(`${options.storageKey}:bottomCollapsed`, 'false');
    }
    bottomMaximized.value = !bottomMaximized.value;
  }

  function resetLeftWidth() {
    leftWidth.value = Math.min(maxLeft, Math.max(minLeft, options.defaultLeftWidth ?? 280));
    writeVal(`${options.storageKey}:leftW`, String(leftWidth.value));
  }

  function resetBottomHeight() {
    bottomHeight.value = Math.min(maxBottom, Math.max(minBottom, options.defaultBottomHeight ?? 290));
    writeVal(`${options.storageKey}:bottomH`, String(bottomHeight.value));
  }

  onUnmounted(() => {
    stopDrag();
  });

  return {
    leftWidth,
    bottomHeight,
    leftCollapsed,
    bottomCollapsed,
    bottomMaximized,
    dragging,
    startLeftResize,
    startBottomResize,
    toggleLeftCollapsed,
    toggleBottomCollapsed,
    toggleBottomMaximized,
    resetLeftWidth,
    resetBottomHeight,
  };
}
