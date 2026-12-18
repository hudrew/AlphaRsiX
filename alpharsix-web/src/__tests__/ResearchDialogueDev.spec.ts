import { flushPromises, mount, type VueWrapper } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ElAlert, ElButton, ElCard, ElTag } from 'element-plus';
import ResearchDialoguePanel from '@/components/ResearchDialoguePanel.vue';
import type { DialogueDevRun, DialogueDevScore } from '@/api/dialogueDev';

const hash = (text: string) => text.repeat(64);
const input = {
  id: '620b3786-dd6d-4292-a1b6-ec85056d259b', label: '已冻结的黄金研究', planSha256: hash('a'), evidenceSha256: hash('b'),
  venue: 'Bybit', brokerSymbol: 'XAUUSD.s', costsVerified: true,
  train: { fromUtcMs: 1735689600000, toUtcMs: 1738368000000 },
  validation: { fromUtcMs: 1738368000000, toUtcMs: 1740787200000 },
};
const readiness = { available: true, reasonCode: 'READY', inputs: [input] };
const queued = { id: '875ed39c-cdbf-4bd1-a39a-367baa4a938f', inputId: input.id, status: 'QUEUED',
  createdAt: '2026-12-19T02:00:00Z', updatedAt: '2026-12-19T02:00:00Z' } satisfies DialogueDevRun;
const score: DialogueDevScore = { utcDays: 5, opportunities: 20, ordinaryAccepted: 10, candidateAccepted: 7,
  ordinaryAcceptedDays: 4, candidateAcceptedDays: 3, baselineMeanUsd: 1.2, ordinaryMeanUsd: -.25, candidateMeanUsd: .3,
  lowerVsBaselineUsd: null, lowerVsOrdinaryUsd: .1 };
const complete: DialogueDevRun = { ...queued, status: 'SUCCEEDED', result: {
  stage: 'DEV', verdict: 'INCONCLUSIVE', planSha256: hash('a'), evidenceSha256: hash('b'), reportSha256: hash('c'),
  training: score, validation: { ...score, candidateMeanUsd: -.4 },
}};
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
type TestResponder = (url: string, options: RequestInit) => Response;
let panel: VueWrapper;
let respond: TestResponder;
let fetchMock: ReturnType<typeof vi.fn<typeof fetch>>;
function open() {
  panel = mount(ResearchDialoguePanel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
  return panel;
}
function button(title: string) {
  return panel.findAll('button').find(el => el.text() === title)!;
}
async function openDev() {
  await button('正式 DEV').trigger('click');
  await flushPromises();
}
async function chooseInput() {
  await panel.get('#dialogue-dev-input').setValue(input.id);
  await panel.get('.dev-confirm input').setValue(true);
}
const isDev = (url: string) => url.startsWith('/api/research/dialogue/dev/');
const writes = () => fetchMock.mock.calls.filter(([url, options]) => isDev(String(url)) && options?.method === 'POST');

beforeEach(() => {
  sessionStorage.clear();
  respond = url => url.endsWith('/readiness') ? json(readiness) : json({ runs: [] });
  fetchMock = vi.fn<typeof fetch>().mockImplementation(async (target, options) => {
    const url = String(target);
    if (isDev(url)) return respond(url, options ?? {});
    if (url.endsWith('/capabilities')) return json({ dataVersion: 'synthetic-xauusd-v1', classification: 'SYNTHETIC', formalAvailable: false, reason: '仅演示' });
    return json([]);
  });
  vi.stubGlobal('fetch', fetchMock);
});
afterEach(() => { panel?.unmount(); vi.unstubAllGlobals(); vi.useRealTimers(); });

describe('formal dialogue DEV mode', () => {
  it('checks approved inputs only after selecting DEV and preserves the synthetic editor', async () => {
    respond = url => url.endsWith('/readiness')
      ? json({ available: false, reasonCode: 'DEV_NO_APPROVED_INPUT', inputs: [] })
      : json({ runs: [] });
    open();
    await flushPromises();
    expect(fetchMock.mock.calls.some(([url]) => isDev(String(url)))).toBe(false);
    await panel.get('textarea').setValue('本地演示草稿');
    await openDev();
    expect(panel.get('.dev-panel').text()).toContain('未发现已批准的正式 DEV 输入');
    expect(button('提交正式 DEV')).toBeUndefined();
    expect(writes()).toHaveLength(0);
    await button('合成演示').trigger('click');
    expect((panel.get('textarea').element as HTMLTextAreaElement).value).toBe('本地演示草稿');
  });

  it('requires explicit confirmation and reuses the same request ID after an uncertain submission', async () => {
    let calls = 0;
    respond = (url, options) => url.endsWith('/readiness') ? json(readiness)
      : options.method === 'POST' ? (++calls === 1 ? json({ error: 'Unavailable' }, 503) : json(queued))
      : json({ runs: [] });
    open();
    await openDev();
    expect(button('提交正式 DEV').attributes('disabled')).toBeDefined();
    await panel.get('#dialogue-dev-input').setValue(input.id);
    expect(panel.get('.dev-panel').text()).toContain('Bybit · XAUUSD.s');
    expect(button('提交正式 DEV').attributes('disabled')).toBeDefined();
    await panel.get('.dev-confirm input').setValue(true);
    await button('提交正式 DEV').trigger('click');
    await flushPromises();
    expect(panel.get('.dev-panel').text()).toContain('提交未能确认');
    await button('提交正式 DEV').trigger('click');
    await flushPromises();
    const payloads = writes().map(([, options]) => JSON.parse(String(options?.body)));
    expect(payloads).toHaveLength(2);
    expect(payloads[0]).toEqual(payloads[1]);
    expect(payloads[0]).toEqual({ inputId: input.id, confirmation: true, idempotencyKey: expect.stringMatching(/^[0-9a-f-]{36}$/) });
    expect(panel.get('.dev-result').text()).toContain('状态：排队');
  });

  it('rechecks changed signed materials rather than carrying approval forward', async () => {
    open();
    await openDev();
    await chooseInput();
    expect(button('提交正式 DEV').attributes('disabled')).toBeUndefined();
    respond = url => url.endsWith('/readiness') ? json({ ...readiness, inputs: [{ ...input, planSha256: hash('d') }] }) : json({ runs: [] });
    await button('重新检查').trigger('click');
    await flushPromises();
    expect(button('提交正式 DEV').attributes('disabled')).toBeDefined();
    expect(panel.get('.dev-fingerprints').text()).toContain(hash('d'));
    expect(writes()).toHaveLength(0);
  });

  it('recovers only returned owner-visible runs on remount and renders bounded TRAIN/VALID metrics', async () => {
    let access = true;
    respond = url => access
      ? (url.endsWith('/readiness') ? json(readiness) : json({ runs: [{ ...complete, rawQuotes: ['DO_NOT_RENDER'], internalPath: '/private/archive' }] }))
      : json({ error: 'Forbidden' }, 403);
    open();
    await openDev();
    panel.unmount();
    open();
    await openDev();
    const results = panel.get('.dev-result');
    expect(results.text()).toContain('状态：已完成');
    expect(results.findAll('caption').map(el => el.text())).toEqual(['TRAIN 对照 · 按同一机会集计算', 'VALID 对照 · 按同一机会集计算']);
    expect(results.text()).toContain('7 / 20');
    expect(results.text()).toContain('-0.400');
    expect(results.text()).toContain('相对原 EA — USD');
    expect(results.text()).not.toContain('DO_NOT_RENDER');
    expect(results.text()).not.toContain('/private/archive');
    expect(writes()).toHaveLength(0);
    access = false;
    await button('刷新任务').trigger('click');
    await flushPromises();
    expect(panel.find('.dev-result').exists()).toBe(false);
    expect(panel.get('.dev-panel').text()).toContain('需要研究管理权限');
  });
});
