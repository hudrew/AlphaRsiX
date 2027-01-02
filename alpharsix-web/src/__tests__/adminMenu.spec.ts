import { describe, expect, it } from 'vitest';
import {
  ADMIN_MENU_TREE,
  buildMenuTarget,
  flattenMenuLeaves,
  normalizeLegacyMenuKey,
  resolveActiveMenu
} from '@/config/adminMenu';

describe('config/adminMenu.ts', () => {
  it('defines 7 domains with 20 balanced leaves covering all 18 primary route paths', () => {
    expect(ADMIN_MENU_TREE).toHaveLength(7);
    const leaves = flattenMenuLeaves();
    expect(leaves).toHaveLength(20);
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

    // No redundant single-child branches anywhere in the tree
    for (const domain of ADMIN_MENU_TREE) {
      for (const branch of domain.branches || []) {
        expect(branch.children.length).toBeGreaterThanOrEqual(2);
      }
    }
  });

  it('matches 1/2/3-level hierarchy to actual domain depth', () => {
    const level1Keys = ADMIN_MENU_TREE.filter((d) => Boolean(d.leaf)).map((d) => d.leaf!.label);
    expect(level1Keys).toEqual(['工作台总览', 'α-Rsi 自进化', '预警中心']);

    const level2Domains = ADMIN_MENU_TREE.filter((d) => Boolean(d.children?.length) && !d.branches?.length).map((d) => d.label);
    expect(level2Domains).toEqual(['行情监控', 'MT5 交易', '量化研究']);

    const level3Domains = ADMIN_MENU_TREE.filter((d) => Boolean(d.branches?.length));
    expect(level3Domains.map((d) => d.label)).toEqual(['系统设置']);
    expect(level3Domains[0].branches!.map((b) => b.label)).toEqual(['核心参数', '集成与运维']);

    const alphaRsi = ADMIN_MENU_TREE.find((d) => d.key === 'domain-alpha-rsi');
    expect(alphaRsi?.leaf?.key).toBe('/alpha-rsi');
    expect(alphaRsi?.leaf?.badgeKey).toBe('rsiRunning');
    expect(alphaRsi?.leaf?.extraBadgeKeys).toEqual([{ key: 'rsiPendingApprove', tone: 'danger' }]);
  });

  it('resolves exact leaves, tab labels, default fallbacks, and legacy tab aliases', () => {
    const radar = resolveActiveMenu('/matrix', 'radar');
    expect(radar?.domain.label).toBe('行情监控');
    expect(radar?.branch).toBeUndefined();
    expect(radar?.leaf.label).toBe('状态矩阵');
    expect(radar?.tabLabel).toBe('跨品种雷达');

    const schedule = resolveActiveMenu('/intel', 'schedule');
    expect(schedule?.domain.label).toBe('系统设置');
    expect(schedule?.branch?.label).toBe('核心参数');
    expect(schedule?.leaf.key).toBe('/intel?tab=schedule');

    const indCfg = resolveActiveMenu('/indicators', 'config');
    expect(indCfg?.domain.label).toBe('系统设置');
    expect(indCfg?.leaf.key).toBe('/indicators?tab=config');

    const aliasMacro = resolveActiveMenu('/datasources', 'macro');
    expect(aliasMacro?.leaf.key).toBe('/external-sources');
    expect(aliasMacro?.tabLabel).toBe('宏观与日历源');

    const aliasReport = resolveActiveMenu('/mt5-backtest', 'report');
    expect(aliasReport?.leaf.key).toBe('/mt5-backtest');
    expect(aliasReport?.tabLabel).toBe('回测存档库');

    const whatIf = resolveActiveMenu('/mt5-backtest', 'what-if');
    expect(whatIf?.domain.label).toBe('MT5 交易');
    expect(whatIf?.leaf.label).toBe('策略回测');
    expect(whatIf?.tabLabel).toBe('What-If 归因');

    const arena = resolveActiveMenu('/alpha-rsi', 'arena');
    expect(arena?.domain.label).toBe('α-Rsi 自进化');
    expect(arena?.branch).toBeUndefined();
    expect(arena?.leaf.key).toBe('/alpha-rsi');
    expect(arena?.tabLabel).toBe('自进化实验场');

    const aliasProfiles = resolveActiveMenu('/alpha-rsi', 'profiles');
    expect(aliasProfiles?.leaf.key).toBe('/alpha-rsi');
    expect(aliasProfiles?.tabLabel).toBe('策略资产与选参');

    const fallbackAlpha = resolveActiveMenu('/alpha-rsi', null);
    expect(fallbackAlpha?.leaf.key).toBe('/alpha-rsi');
    expect(fallbackAlpha?.tabLabel).toBeUndefined();

    const aliasAlertsSymbols = resolveActiveMenu('/alerts', 'symbols');
    expect(aliasAlertsSymbols?.leaf.key).toBe('/alerts');
    expect(aliasAlertsSymbols?.tabLabel).toBe('提醒配置');

    const aliasCalGuide = resolveActiveMenu('/calendar', 'guide');
    expect(aliasCalGuide?.leaf.key).toBe('/calendar');
    expect(aliasCalGuide?.tabLabel).toBe('财经日历');

    expect(buildMenuTarget({ path: '/alerts', tab: 'history' })).toEqual({
      path: '/alerts',
      query: { tab: 'history' }
    });
    expect(buildMenuTarget({ path: '/dashboard' })).toEqual({ path: '/dashboard' });
  });

  it('normalizes legacy favorite menu keys cleanly', () => {
    expect(normalizeLegacyMenuKey('/mt5-trading?tab=control')).toBe('/mt5-trading');
    expect(normalizeLegacyMenuKey('/alerts?tab=history')).toBe('/alerts');
    expect(normalizeLegacyMenuKey('/matrix?tab=matrix')).toBe('/matrix');
    expect(normalizeLegacyMenuKey('/mt5-backtest?tab=runner')).toBe('/mt5-backtest');
    expect(normalizeLegacyMenuKey('/datasources?tab=macro')).toBe('/external-sources');
    expect(normalizeLegacyMenuKey('/indicators?tab=radar')).toBe('/indicators?tab=radar');
    expect(normalizeLegacyMenuKey('/indicators?tab=config')).toBe('/indicators?tab=config');
    expect(normalizeLegacyMenuKey('/non-existent')).toBeNull();
  });
});
