import { flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ElAlert, ElButton, ElCard, ElTag } from 'element-plus';
import Panel from '@/components/ResearchDialoguePanel.vue';
import { dialogueResearch } from '@/api/dialogueResearch';
import type { DialogueCard, DialogueRun } from '@/api/dialogueResearch';
import { downloadTextFile } from '@/api/client';

vi.mock('@/api/client', () => ({ downloadTextFile: vi.fn() }));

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

  it('uses the same cards, warning and primary actions as the research console', async () => {
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    expect(panel.findAll('.el-card')).toHaveLength(2);
    expect(panel.get('.el-alert--warning').text()).toContain('合成演示 · 证据不足');
    expect(button('生成研究卡').classes()).toContain('el-button--primary');
    expect(button('研究卡').attributes('aria-pressed')).toBe('true');
    await button('数据检查').trigger('click');
    expect(button('研究卡').attributes('aria-pressed')).toBe('false');
    expect(button('数据检查').attributes('aria-pressed')).toBe('true');
  });

  it('requires confirmation, submits frozen rules once and shows only insufficient evidence', async () => {
    api.draft.mockResolvedValue({ card: { ...card }, needsReview: ['确认观察窗'], source: 'LOCAL_TEMPLATE' });
    api.submit.mockResolvedValue(completed);
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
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

  it('updates the one-line rule and shows threshold and advanced errors beside their controls', async () => {
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    expect(panel.get('.rule-summary').text()).toBe('过去 5 秒位移 → 未来 10 秒是否延续');
    const windows = panel.findAll('select');
    await windows[0].setValue('10');
    await windows[1].setValue('30');
    await windows[2].setValue('SHORT');
    expect(panel.get('.rule-summary').text()).toBe('过去 10 秒向下位移 → 未来 30 秒是否延续');

    const threshold = panel.findAll('input[type=number]')[0];
    await threshold.setValue('');
    expect(threshold.attributes('aria-invalid')).toBe('true');
    expect(panel.get('#' + threshold.attributes('aria-describedby')).text()).toContain('0.01–100');
    await panel.get('input[type=checkbox]').setValue(true);
    expect(button('确认并运行').attributes('disabled')).toBeDefined();
    await threshold.setValue(.25);

    expect(button('高级设置（报价与成本）').attributes('aria-expanded')).toBe('false');
    expect(panel.get('#dialogue-advanced-settings').attributes('style')).toContain('display: none');
    await button('高级设置（报价与成本）').trigger('click');
    expect(button('收起高级设置').attributes('aria-expanded')).toBe('true');
    const delay = panel.get('#dialogue-advanced-settings').findAll('input')[1];
    await delay.setValue(2001);
    expect(delay.attributes('aria-invalid')).toBe('true');
    expect(panel.get('#' + delay.attributes('aria-describedby')).text()).toContain('0–2000');
    await button('收起高级设置').trigger('click');
    expect(panel.text()).toContain('高级设置有待修正');
    expect(button('确认并运行').attributes('disabled')).toBeDefined();
  });

  it('shows a failing data check and an explicit retry by the run action', async () => {
    api.capabilities
      .mockRejectedValueOnce(new Error('数据检查不可用'))
      .mockResolvedValueOnce({
        dataVersion: 'synthetic-xauusd-v1', classification: 'SYNTHETIC', formalAvailable: false, reason: '仅演示',
      });
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    await panel.get('input[type=checkbox]').setValue(true);
    const runActions = button('确认并运行').element.parentElement;
    expect(runActions?.textContent).toContain('数据检查不可用');
    expect(runActions?.textContent).toContain('重新检查数据');
    expect(button('确认并运行').attributes('disabled')).toBeDefined();

    await button('重新检查数据').trigger('click');
    await flushPromises();
    expect(runActions?.textContent).toContain('合成双边报价已就绪');
    expect(button('确认并运行').attributes('disabled')).toBeUndefined();
    expect(api.capabilities).toHaveBeenCalledTimes(2);
    expect(api.submit).not.toHaveBeenCalled();
    expect(api.draft).not.toHaveBeenCalled();
  });

  it('keeps the session on refresh and does not resubmit a queued task', async () => {
    api.list.mockResolvedValueOnce([{ ...completed, state: 'QUEUED', result: undefined }]);
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    const original = api.list.mock.calls[0][0];
    panel.unmount();
    api.list.mockResolvedValueOnce([completed]);
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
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
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    await panel.get('input[type=checkbox]').setValue(true);
    expect(button('确认并运行').attributes('disabled')).toBeDefined();
    await button('数据检查').trigger('click');
    expect(panel.text()).toContain('不支持的数据来源');
    expect(api.submit).not.toHaveBeenCalled();
  });

  it('uses only the template without explicit consent and unchecks model access after one request', async () => {
    api.capabilities.mockResolvedValue({
      dataVersion: 'synthetic-xauusd-v1', classification: 'SYNTHETIC', formalAvailable: false,
      reason: '仅演示', modelAvailable: true,
    });
    api.draft
      .mockResolvedValueOnce({ card: { ...card }, needsReview: [], source: 'LOCAL_TEMPLATE' })
      .mockResolvedValueOnce({ card: { ...card }, needsReview: ['检查候选阈值'], source: 'LOCAL_MODEL' })
      .mockResolvedValueOnce({ card: { ...card }, needsReview: ['本地模型暂不可用，已回退模板'], source: 'LOCAL_TEMPLATE' });
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    const modelCheckbox = () => panel.get<HTMLInputElement>('#dialogue-use-local-model');
    const first = '黄金过去 5 秒涨跌，未来 30 秒是否顺势？';
    const second = '黄金过去 10 秒涨跌，未来 30 秒是否顺势？';
    await panel.get('textarea').setValue(first);
    await modelCheckbox().setValue(true);
    await panel.get('textarea').setValue(second);
    expect(modelCheckbox().element.checked).toBe(false);
    await button('生成研究卡').trigger('click');
    await flushPromises();
    expect(api.draft.mock.calls[0]).toEqual([second]);
    expect(panel.text()).toContain('草稿来源：本地模板');

    await modelCheckbox().setValue(true);
    await button('生成研究卡').trigger('click');
    await flushPromises();
    expect(api.draft.mock.calls[1]).toEqual([second, true]);
    expect(modelCheckbox().element.checked).toBe(false);
    expect(panel.text()).toContain('草稿来源：本地模型');
    expect(panel.text()).toContain('检查候选阈值');

    await modelCheckbox().setValue(true);
    await button('生成研究卡').trigger('click');
    await flushPromises();
    expect(api.draft.mock.calls[2]).toEqual([second, true]);
    expect(panel.text()).toContain('草稿来源：本地模板');
    expect(panel.text()).toContain('本地模型暂不可用，已回退模板');
    expect(panel.text()).not.toContain('草稿来源：本地模型');
  });

  it('does not show model opt-in when capability is absent', async () => {
    api.draft.mockResolvedValue({ card: { ...card }, needsReview: [], source: 'LOCAL_TEMPLATE' });
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    expect(panel.find('#dialogue-use-local-model').exists()).toBe(false);
    const question = '黄金过去 5 秒涨跌';
    await panel.get('textarea').setValue(question);
    await button('生成研究卡').trigger('click');
    await flushPromises();
    expect(api.draft.mock.calls).toEqual([[question]]);
  });


  it('downloads only the completed synthetic receipt, without session metadata or question', async () => {
    const noisy = {
      ...completed, sessionId: 'private-session', question: 'private-question', secret: 'private-secret',
      card: { ...completed.card, leaked: 'private-card-field' },
      result: { ...completed.result, cells: [{ ...completed.result.cells[0], debug: 'private-result-field' }] },
    };
    api.list.mockResolvedValue([noisy]);
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    await button('结果').trigger('click');
    await button('下载合成演示 JSON').trigger('click');
    const download = vi.mocked(downloadTextFile).mock.calls[0];
    expect(download[0]).toBe('alpharsix-synthetic-research-receipt.json');
    expect(download[2]).toBe('application/json;charset=utf-8');
    expect(download[1]).not.toContain('private-');
    expect(JSON.parse(download[1])).toMatchObject({
      classification: 'SYNTHETIC', result: { disposition: 'INSUFFICIENT_EVIDENCE' }, card: { symbol: 'XAUUSD.s' },
    });
  });

  it('compares frozen versions, flags different costs and ignores a stale earlier read', async () => {
    const left = { ...completed, cardHash: 'older-selection-hash' };
    const right = { ...completed, cardHash: 'right-hash', id: 'b7389f1d-5daf-40a4-a931-38304e7ab22c' };
    const latest = {
      ...completed, cardHash: 'latest-hash', id: 'c7389f1d-5daf-40a4-a931-38304e7ab22c',
      card: { ...completed.card, commissionUsd: .25 },
    };
    let finishOlder!: (run: DialogueRun) => void;
    const oldResponse = new Promise<DialogueRun>(resolve => { finishOlder = resolve; });
    api.list.mockResolvedValue([latest, right, left]);
    api.read.mockImplementation(async (_, id) => {
      if (id === left.id) return oldResponse;
      return id === right.id ? right : latest;
    });
    panel = mount(Panel, { global: { components: { ElAlert, ElButton, ElCard, ElTag } } });
    await flushPromises();
    await button('版本').trigger('click');
    const selections = panel.findAll('select');
    await selections[0].setValue(left.id);
    await selections[1].setValue(right.id);
    await button('比较版本').trigger('click');
    expect(panel.text()).toContain('正在读取');
    await selections[0].setValue(latest.id);
    await button('比较版本').trigger('click');
    await flushPromises();
    expect(panel.text()).toContain('不可直接比较结果');
    expect(panel.text()).toContain('往返佣金（USD／单位） · 有变更');
    expect(panel.text()).toContain('right-hash');
    finishOlder(left);
    await flushPromises();
    expect(panel.text()).not.toContain('older-selection-hash');
    expect(panel.text()).toContain('latest-hash');
  });

});
