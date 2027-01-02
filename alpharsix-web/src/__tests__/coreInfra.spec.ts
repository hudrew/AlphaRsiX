import { KeepAlive, defineComponent, h, nextTick, ref } from 'vue';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import ElementPlus from 'element-plus';
import { usePolling } from '@/composables/usePolling';
import { useSseStream } from '@/composables/useSseStream';
import { useECharts } from '@/composables/useECharts';
import AppErrorBoundary from '@/components/AppErrorBoundary.vue';
import { clearRecentClientIssues, getRecentClientIssues } from '@/utils/diagnostics';

const chartMock = vi.hoisted(() => ({
  resize: vi.fn(),
  dispose: vi.fn(),
  setOption: vi.fn()
}));

vi.mock('@/utils/echarts', () => ({
  init: vi.fn(() => chartMock)
}));

enableAutoUnmount(afterEach);

describe('core frontend infrastructure composables & error boundary', () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
    clearRecentClientIssues();
  });

  it('pauses usePolling while document is hidden and reports errors via onError', async () => {
    vi.useFakeTimers();
    const task = vi.fn().mockRejectedValueOnce(new Error('poll boom')).mockResolvedValue(undefined);
    const onError = vi.fn();

    let visibility = 'visible';
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => visibility
    });

    const Host = defineComponent({
      setup() {
        const polling = usePolling(task, 1000, {
          immediate: false,
          autoStart: true,
          pauseWhenHidden: true,
          onError
        });
        return { polling };
      },
      template: '<div />'
    });

    mount(Host);
    await vi.advanceTimersByTimeAsync(1000);
    expect(task).toHaveBeenCalledTimes(1);
    expect(onError).toHaveBeenCalledTimes(1);

    visibility = 'hidden';
    await vi.advanceTimersByTimeAsync(3000);
    expect(task).toHaveBeenCalledTimes(1);

    visibility = 'visible';
    await vi.advanceTimersByTimeAsync(1000);
    expect(task).toHaveBeenCalledTimes(2);
  });

  it('pauses usePolling while parked in KeepAlive and resumes on activation', async () => {
    vi.useFakeTimers();
    const task = vi.fn().mockResolvedValue(undefined);

    const Poller = defineComponent({
      name: 'Poller',
      setup() {
        usePolling(task, 1000, { immediate: false, autoStart: true });
        return {};
      },
      template: '<div class="poller" />'
    });
    const Other = defineComponent({ name: 'Other', template: '<div class="other" />' });

    const active = ref(true);
    const Host = defineComponent({
      components: { KeepAlive, Poller, Other },
      setup() { return { active }; },
      template: '<KeepAlive><component :is="active ? \'Poller\' : \'Other\'" /></KeepAlive>'
    });

    mount(Host);
    await vi.advanceTimersByTimeAsync(1000);
    expect(task).toHaveBeenCalledTimes(1);

    active.value = false;
    await nextTick();
    await vi.advanceTimersByTimeAsync(4000);
    expect(task).toHaveBeenCalledTimes(1);

    active.value = true;
    await nextTick();
    await vi.advanceTimersByTimeAsync(1000);
    expect(task).toHaveBeenCalledTimes(2);
  });

  it('prevents useSseStream from starting fallback polling before connect() is called', async () => {
    vi.useFakeTimers();
    const onPoll = vi.fn().mockResolvedValue(undefined);

    const Host = defineComponent({
      setup() {
        const stream = useSseStream({
          events: ['UPDATE'],
          onMessage: vi.fn(),
          onPoll,
          pollIntervalMs: 500
        });
        return { stream };
      },
      template: '<div />'
    });

    mount(Host);
    await vi.advanceTimersByTimeAsync(2000);
    expect(onPoll).not.toHaveBeenCalled();
  });

  it('throttles ResizeObserver events in useECharts with requestAnimationFrame', () => {
    setActivePinia(createPinia());
    chartMock.resize.mockClear();

    let roCallback: (() => void) | null = null;
    class FakeResizeObserver {
      constructor(cb: () => void) {
        roCallback = cb;
      }
      observe() {}
      disconnect() {}
    }
    vi.stubGlobal('ResizeObserver', FakeResizeObserver);

    let rafQueue: FrameRequestCallback[] = [];
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
      rafQueue.push(cb);
      return rafQueue.length;
    });
    vi.stubGlobal('cancelAnimationFrame', vi.fn());

    const Host = defineComponent({
      setup() {
        const el = ref<HTMLElement | null>(null);
        const { ensureChart } = useECharts(el);
        return { el, ensureChart };
      },
      template: '<div ref="el" />'
    });

    const wrapper = mount(Host);
    (wrapper.vm as unknown as { ensureChart: () => unknown }).ensureChart();

    expect(roCallback).not.toBeNull();
    roCallback!();
    roCallback!();
    roCallback!();

    expect(rafQueue).toHaveLength(1);
    expect(chartMock.resize).not.toHaveBeenCalled();

    rafQueue[0](16);
    expect(chartMock.resize).toHaveBeenCalledTimes(1);
    vi.unstubAllGlobals();
  });

  it('isolates child render exceptions in AppErrorBoundary and logs diagnostic entry', async () => {
    const shouldThrow = ref(true);
    const BrokenChild = defineComponent({
      setup() {
        return () => {
          if (shouldThrow.value) {
            throw new Error('simulated view crash');
          }
          return h('div', { class: 'recovered-view' }, 'Recovered OK');
        };
      }
    });

    const Host = defineComponent({
      components: { AppErrorBoundary, BrokenChild },
      template: '<AppErrorBoundary><BrokenChild /></AppErrorBoundary>'
    });

    const wrapper = mount(Host, {
      global: { plugins: [ElementPlus] }
    });

    await flushPromises();
    expect(wrapper.find('[role="alert"]').exists()).toBe(true);
    expect(wrapper.text()).toContain('simulated view crash');
    expect(getRecentClientIssues().some((e) => e.scope === 'AppErrorBoundary')).toBe(true);

    shouldThrow.value = false;
    await wrapper.find('button').trigger('click');
    await flushPromises();
    expect(wrapper.find('.recovered-view').exists()).toBe(true);
  });
});
