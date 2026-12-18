import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import Panel from '@/components/ResearchDialoguePanel.vue';
import { dialogueResearch } from '@/api/dialogueResearch';
import type { DialogueCard } from '@/api/dialogueResearch';

vi.mock('@/api/dialogueResearch', () => ({
  dialogueResearch: { capabilities: vi.fn(), draft: vi.fn(), submit: vi.fn(), list: vi.fn(), read: vi.fn(), cancel: vi.fn(), retry: vi.fn() },
}));

const api = vi.mocked(dialogueResearch);
const id = '57389f1d-5daf-40a4-a931-38304e7ab22c';
const card: DialogueCard = {
  symbol: 'XAUUSD.s', observationSeconds: 5, outcomeSeconds: 30,
  thresholdMinUsd: .5, thresholdStepUsd: .25, thresholdMaxUsd: 1, direction: 'BOTH',
  priceLevelMode: 'RANGE_15M', quoteAgeMs: 1000, delayMs: 0, commissionUsd: 0, slippageUsd: 0,
};
const completed = {
  id, card, state: 'COMPLETED' as const, cardHash: 'fixture-hash',
  createdAtUtcMs: 1700000000000, dataVersion: 'synthetic-xauusd-v1' as const,
  result: { disposition: 'INSUFFICIENT_EVIDENCE' as const, events: 1,
    cells: [{ band: 'LOW' as const, direction: 'LONG' as const, thresholdUsd: .5, events: 1, hits: 1, netMeanUsd: -.2 }] },
};

describe('对话研究合成演示', () => {
  let panel: ReturnType<typeof mount>;
  const button = (name: string) => panel.findAll('button').find(b => b.text() === name)!;
  beforeEach(() => {
    vi.resetAllMocks();
    sessionStorage.clear();
    api.capabilities.mockResolvedValue({
      dataVersion: 'synthetic-xauusd-v1', classification: 'SYNTHETIC', formalAvailable: false, reason: '仅演示',
    });
    api.list.mockResolvedValue([]);
  });
  afterEach(() => panel?.unmount());

  it('requires confirmation, submits frozen rules once and shows only insufficient evidence', async () => {
    api.draft.mockResolvedValue({ card: { ...card }, needsReview: ['确认观察窗'], source: 'LOCAL_TEMPLATE' });
    api.submit.mockResolvedValue(completed);
    panel = mount(Panel);
    await flushPromises();
    expect(button('确认并运行').attributes('disabled')).toBeDefined();
    await panel.get('textarea').setValue('5 秒上涨黄金，未来 30 秒是否顺势？');
    await button('生成研究卡').trigger('click');
    await flushPromises();
    expect(panel.text()).toContain('确认观察窗');
    await panel.get('input[type=checkbox]').setValue(true);
    await panel.get('input[type=number]').setValue(.75);
    expect(button('确认并运行').attributes('disabled')).toBeDefined();
    await panel.get('input[type=checkbox]').setValue(true);
    await button('确认并运行').trigger('click');
    await flushPromises();
    expect(api.submit).toHaveBeenCalledTimes(1);
    expect(api.submit.mock.calls[0].slice(1)).toEqual(['synthetic-xauusd-v1', { ...card, thresholdMinUsd: .75 }]);
    expect(panel.text()).toContain('不能给出盈利阈值');
    expect(panel.text()).toContain('1 / 1 / -0.200');
  });

  it('keeps the session on refresh and does not resubmit a queued task', async () => {
    api.list.mockResolvedValueOnce([{ ...completed, state: 'QUEUED', result: undefined }]);
    panel = mount(Panel);
    await flushPromises();
    const original = api.list.mock.calls[0][0];
    panel.unmount();
    api.list.mockResolvedValueOnce([completed]);
    panel = mount(Panel);
    await flushPromises();
    await button('结果').trigger('click');
    expect(api.list.mock.calls[1][0]).toBe(original);
    expect(api.submit).not.toHaveBeenCalled();
    expect(panel.text()).toContain('已完成');
    await button('新会话').trigger('click');
    await button('版本').trigger('click');
    await button('重新读取版本').trigger('click');
    expect(api.list.mock.calls[2][0]).not.toBe(original);
  });

  it('blocks run when the server advertises a non-demo data source', async () => {
    api.capabilities.mockResolvedValue({ dataVersion: 'train', classification: 'TRAIN', formalAvailable: true } as never);
    panel = mount(Panel);
    await flushPromises();
    await panel.get('input[type=checkbox]').setValue(true);
    expect(button('确认并运行').attributes('disabled')).toBeDefined();
    await button('数据检查').trigger('click');
    expect(panel.text()).toContain('不支持的数据来源');
    expect(api.submit).not.toHaveBeenCalled();
  });
});
