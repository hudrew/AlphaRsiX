import { mount } from '@vue/test-utils';
import { expect, it } from 'vitest';
import MarketFeedBadge from '@/components/MarketFeedBadge.vue';

it('keeps quote age separate from the chart candle and never calls a local fallback live', async () => {
  const at = 1_700_000_000_000;
  const badge = mount(MarketFeedBadge, { props: {
    quote: { sourceId: 'backup', sourceName: '备用报价', status: 'LIVE', lastBarUtcMs: at, fallback: true, spreadSource: 'MT5_QUOTE', spreadPrice: .25, warmupStatus: 'PARTIAL' },
    nowMs: at + 300_000, candleUtcMs: at - 600_000, threshold: 300,
  } });
  try {
    expect(badge.text()).toContain('备用报价 · 在线批次');
    expect(badge.text()).toContain('备用源');
    expect(badge.text()).toContain('源 M1');
    expect(badge.text()).toContain('MT5 上报点差 0.25');
    expect(badge.text()).toContain('高周期预热数据不足');
    expect(badge.text()).toContain('当前周期末棒');
    await badge.setProps({ nowMs: at + 300_001 });
    expect(badge.text()).toContain('数据已过时');
    await badge.setProps({ quote: {
      sourceId: 'local-csv', sourceName: '本地文件', status: 'OFFLINE', lastBarUtcMs: null, fallback: true,
    } });
    expect(badge.text()).toContain('离线 CSV');
    expect(badge.text()).not.toContain('源 M1');
    expect(badge.text()).not.toContain('在线批次');
  } finally {
    badge.unmount();
  }
});
