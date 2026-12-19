import { describe, expect, it } from 'vitest';
import { ADMIN_MENU_TREE, buildMenuTarget, flattenMenuLeaves, resolveActiveMenu } from '@/config/adminMenu';

describe('config/adminMenu.ts', () => {
  it('defines 7 business domains covering all 18 primary route paths with unique keys', () => {
    expect(ADMIN_MENU_TREE).toHaveLength(7);
    const leaves = flattenMenuLeaves();
    const keys = leaves.map((l) => l.key);
    expect(new Set(keys).size).toBe(keys.length);

    const expectedPaths = [
      '/dashboard', '/matrix', '/intel', '/chart', '/indicators', '/calendar',
      '/mt5-trading', '/mt5-backtest', '/alpha-rsi', '/alerts', '/scorecard', '/tasks',
      '/data', '/instruments', '/engine-config', '/external-sources',
      '/ai-center', '/system'
    ];
    const coveredPaths = new Set(leaves.map((l) => l.path));
    for (const p of expectedPaths) {
      expect(coveredPaths.has(p)).toBe(true);
    }
  });

  it('resolves exact 3-level leaves, default fallbacks, and legacy tab aliases', () => {
    const radar = resolveActiveMenu('/matrix', 'radar');
    expect(radar?.domain.label).toBe('行情监控');
    expect(radar?.branch?.label).toBe('行情态势');
    expect(radar?.leaf.label).toBe('跨品种雷达');

    const schedule = resolveActiveMenu('/intel', 'schedule');
    expect(schedule?.domain.label).toBe('系统设置');
    expect(schedule?.leaf.key).toBe('/intel?tab=schedule');

    const indCfg = resolveActiveMenu('/indicators', 'config');
    expect(indCfg?.domain.label).toBe('系统设置');
    expect(indCfg?.leaf.key).toBe('/indicators?tab=config');

    const aliasMacro = resolveActiveMenu('/datasources', 'macro');
    expect(aliasMacro?.leaf.key).toBe('/external-sources?tab=macro-cal');

    const aliasReport = resolveActiveMenu('/mt5-backtest', 'report');
    expect(aliasReport?.leaf.key).toBe('/mt5-backtest?tab=archives');

    const whatIf = resolveActiveMenu('/mt5-backtest', 'what-if');
    expect(whatIf?.domain.label).toBe('MT5 交易');
    expect(whatIf?.leaf.label).toBe('What-If 归因');

    const portfolio = resolveActiveMenu('/mt5-backtest', 'portfolio');
    expect(portfolio?.domain.label).toBe('MT5 交易');
    expect(portfolio?.leaf.label).toBe('组合相关性');

    expect(buildMenuTarget({ path: '/alerts', tab: 'history' })).toEqual({
      path: '/alerts',
      query: { tab: 'history' }
    });
    expect(buildMenuTarget({ path: '/dashboard' })).toEqual({ path: '/dashboard' });
  });
});
