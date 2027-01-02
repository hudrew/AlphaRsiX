export type MenuBadgeKey =
  | 'mt5Positions'
  | 'mt5BtRunning'
  | 'rsiRunning'
  | 'rsiPendingApprove'
  | 'imminentGold'
  | 'unreadAlerts'
  | 'runningTasks';

export interface ExtraMenuBadge {
  key: MenuBadgeKey;
  tone?: 'danger' | 'primary';
}

export interface MenuLeaf {
  key: string;
  path: string;
  tab?: string;
  label: string;
  icon: string;
  keywords?: string[];
  badgeKey?: MenuBadgeKey;
  badgeTone?: 'danger' | 'primary';
  extraBadgeKeys?: ExtraMenuBadge[];
  pinned?: boolean;
}

export interface MenuBranch {
  key: string;
  label: string;
  icon: string;
  children: MenuLeaf[];
}

export interface MenuDomain {
  key: string;
  label: string;
  icon: string;
  leaf?: MenuLeaf;
  children?: MenuLeaf[];
  branches?: MenuBranch[];
}

export interface ResolvedMenu {
  domain: MenuDomain;
  branch?: MenuBranch;
  leaf: MenuLeaf;
  tabLabel?: string;
}

/**
 * 1/2/3-level navigation hierarchy matched to actual domain depth (Phase 1 UX refactor):
 * - Level 1 direct entries: single-workspace high-frequency hubs (工作台总览, α-Rsi 自进化, 预警中心)
 * - Level 2 domains: multi-workspace domains where in-page tabs stay inside the view (行情监控, MT5 交易, 量化研究)
 * - Level 3 domain: 系统设置 (balanced into 核心参数 & 集成与运维)
 */
export const ADMIN_MENU_TREE: MenuDomain[] = [
  {
    key: 'domain-overview',
    label: '工作总览',
    icon: 'Odometer',
    leaf: {
      key: '/dashboard',
      path: '/dashboard',
      label: '工作台总览',
      icon: 'Odometer',
      keywords: ['首页', '总览', '指挥总览', 'dashboard', 'home', 'kpi'],
      pinned: true
    }
  },
  {
    key: 'domain-market',
    label: '行情监控',
    icon: 'Monitor',
    children: [
      {
        key: '/chart',
        path: '/chart',
        label: 'K 线复盘',
        icon: 'TrendCharts',
        keywords: ['chart', 'k线', '全周期 K 线复盘', 'vpvr', '订单流', '资金炸弹']
      },
      {
        key: '/matrix',
        path: '/matrix',
        label: '状态矩阵',
        icon: 'Grid',
        keywords: ['matrix', '矩阵', '全景状态矩阵', '八周期', '8周期', '跨品种雷达', '货币强弱', '相关性', 'cross', 'radar']
      },
      {
        key: '/indicators?tab=radar',
        path: '/indicators',
        tab: 'radar',
        label: '指标雷达',
        icon: 'DataLine',
        keywords: ['indicators', '指标', '技术指标扫描雷达', 'rsi', 'ema', 'macd', 'boll']
      },
      {
        key: '/intel?tab=briefing',
        path: '/intel',
        tab: 'briefing',
        label: '盘前与宏观',
        icon: 'Compass',
        keywords: ['intel', '三盘', '前瞻', '盘前瞻与宏观情报', '宏观', 'dxy', '关键位']
      },
      {
        key: '/calendar',
        path: '/calendar',
        label: '财经日历与资讯',
        icon: 'Calendar',
        keywords: ['calendar', '日历', '财经事件日历', '非农', 'nfp', 'cpi', 'fomc', '黄金资讯', '金十', '快讯', '新闻', '事件预判', '冲击模板'],
        badgeKey: 'imminentGold',
        badgeTone: 'danger'
      }
    ]
  },
  {
    key: 'domain-mt5',
    label: 'MT5 交易',
    icon: 'SwitchButton',
    children: [
      {
        key: '/mt5-trading',
        path: '/mt5-trading',
        label: '实盘终端',
        icon: 'SwitchButton',
        keywords: ['mt5', '实盘', '开关', '策略开关与实时持仓', '持仓', '净值', '平仓', '风控审计', 'magic', 'deals', 'audit'],
        badgeKey: 'mt5Positions',
        badgeTone: 'primary'
      },
      {
        key: '/mt5-backtest',
        path: '/mt5-backtest',
        label: '策略回测',
        icon: 'Cpu',
        keywords: ['mt5', '回测', '控制台', '存档库', '报告', 'ai诊断', '版本对比', 'what-if', '归因', '组合相关性', 'agent', 'tester', 'ea', 'set'],
        badgeKey: 'mt5BtRunning',
        badgeTone: 'primary'
      }
    ]
  },
  {
    key: 'domain-alpha-rsi',
    label: 'α-Rsi 自进化',
    icon: 'MagicStick',
    leaf: {
      key: '/alpha-rsi',
      path: '/alpha-rsi',
      label: 'α-Rsi 自进化',
      icon: 'MagicStick',
      keywords: ['α-rsi', 'alpha-rsi', '策略', 'ea', 'mq5', 'set', '选参', '数据归因', '找规律', '热力图', '因子挖掘', '自进化实验场', '战役', 'harness', 'langgraph', '盲测', 'holdout', '晋升', '审批', '漂移', '导出', '门禁配置'],
      badgeKey: 'rsiRunning',
      badgeTone: 'primary',
      extraBadgeKeys: [{ key: 'rsiPendingApprove', tone: 'danger' }]
    }
  },
  {
    key: 'domain-alerts',
    label: '预警中心',
    icon: 'Bell',
    leaf: {
      key: '/alerts',
      path: '/alerts',
      label: '预警中心',
      icon: 'Bell',
      keywords: ['alerts', '预警', '提醒', '实时消息流', '告警', '条件预警', '价位预警', '规则胜率榜', '监控品种', '免打扰', '冷却'],
      badgeKey: 'unreadAlerts',
      badgeTone: 'danger'
    }
  },
  {
    key: 'domain-lab',
    label: '量化研究',
    icon: 'DataAnalysis',
    children: [
      {
        key: '/scorecard',
        path: '/scorecard',
        label: '评估与红线',
        icon: 'DataAnalysis',
        keywords: ['scorecard', '红线', '三维评估', '混淆矩阵', '分离度', 'oos', '滚动验证', 'walk-forward']
      },
      {
        key: '/tasks',
        path: '/tasks',
        label: '任务与批次',
        icon: 'VideoPlay',
        keywords: ['tasks', 'runs', '引擎任务', '历史批次', '回放', '参数对比', '参数扫描', '参数高原', 'diff', 'grid'],
        badgeKey: 'runningTasks',
        badgeTone: 'primary'
      },
      {
        key: '/data',
        path: '/data',
        label: '离线数据管理',
        icon: 'FolderOpened',
        keywords: ['data', 'tick', 'csv', '质量体检', '预热', 'warmup', 'bar', '种子']
      }
    ]
  },
  {
    key: 'domain-settings',
    label: '系统设置',
    icon: 'Setting',
    branches: [
      {
        key: 'branch-cfg-core',
        label: '核心参数',
        icon: 'Setting',
        children: [
          {
            key: '/instruments',
            path: '/instruments',
            label: '品种规格',
            icon: 'Coin',
            keywords: ['instruments', '品种', '品种规格管理', 'pipsize', '滑点', '手续费']
          },
          {
            key: '/engine-config',
            path: '/engine-config',
            label: '引擎参数',
            icon: 'Setting',
            keywords: ['engine', 'yaml', '引擎三层参数配置', '三层参数', 'profile', '阈值']
          },
          {
            key: '/indicators?tab=config',
            path: '/indicators',
            tab: 'config',
            label: '指标参数',
            icon: 'SetUp',
            keywords: ['indicators', 'yaml', '技术指标计算参数', '指标参数', 'vpvr', '订单流']
          },
          {
            key: '/intel?tab=schedule',
            path: '/intel',
            tab: 'schedule',
            label: '定时调度',
            icon: 'Timer',
            keywords: ['quartz', 'cron', '定时', '定时调度配置', '调度', '三盘']
          }
        ]
      },
      {
        key: 'branch-cfg-external',
        label: '集成与运维',
        icon: 'Connection',
        children: [
          {
            key: '/external-sources',
            path: '/external-sources',
            label: '数据与通道',
            icon: 'Connection',
            keywords: ['kline', '数据源', 'yahoo', 'twelvedata', '宏观源', '日历源', '新闻资讯源', 'rss', 'telegram', 'webhook', '钉钉', '飞书', 'proxy', '出网代理']
          },
          {
            key: '/ai-center',
            path: '/ai-center',
            label: 'AI 中心',
            icon: 'MagicStick',
            keywords: ['ai', 'llm', '模型', '模型与路由', 'deepseek', 'qwen', '缓存与护栏', '研判审计', 'rag', '否决']
          },
          {
            key: '/system',
            path: '/system',
            label: '运维监控',
            icon: 'Monitor',
            keywords: ['system', 'jvm', 'postgres', '运行与数据库', '配置快照', '一键回滚', 'diff', '系统日志', 'logback']
          }
        ]
      }
    ]
  }
];

export interface FlattenedMenuItem extends MenuLeaf {
  domainLabel: string;
  branchLabel?: string;
}

export function flattenMenuLeaves(): FlattenedMenuItem[] {
  const result: FlattenedMenuItem[] = [];
  for (const domain of ADMIN_MENU_TREE) {
    if (domain.leaf) {
      result.push({ ...domain.leaf, domainLabel: domain.label });
    }
    for (const leaf of domain.children || []) {
      result.push({ ...leaf, domainLabel: domain.label });
    }
    for (const branch of domain.branches || []) {
      for (const leaf of branch.children) {
        result.push({
          ...leaf,
          domainLabel: domain.label,
          branchLabel: branch.label
        });
      }
    }
  }
  return result;
}

export function buildMenuTarget(leaf: Pick<MenuLeaf, 'path' | 'tab'>) {
  return leaf.tab ? { path: leaf.path, query: { tab: leaf.tab } } : { path: leaf.path };
}

/**
 * Resolve current route path + query.tab to a menu node.
 * Legacy/alias tabs are mapped cleanly so sidebar highlight, breadcrumb, and TagsView stay consistent.
 */
const TAB_ALIASES: Record<string, Record<string, string>> = {
  '/external-sources': {
    macro: 'macro-cal',
    calendar: 'macro-cal',
    ai: 'kline'
  },
  '/mt5-backtest': {
    report: 'archives',
    ai: 'archives'
  },
  '/alpha-rsi': {
    profiles: 'assets',
    strategy: 'assets',
    params: 'assets'
  },
  '/alerts': {
    symbols: 'rules'
  },
  '/calendar': {
    guide: 'calendar'
  }
};

const TAB_LABELS: Record<string, Record<string, string>> = {
  '/matrix': {
    matrix: '状态矩阵',
    radar: '跨品种雷达'
  },
  '/calendar': {
    calendar: '财经日历',
    news: '黄金资讯',
    outlook: '事件预判',
    guide: '冲击规律手册'
  },
  '/mt5-trading': {
    control: '策略与持仓',
    deals: '净值与平仓',
    audit: '风控审计'
  },
  '/mt5-backtest': {
    runner: '回测控制台',
    archives: '回测存档库',
    compare: '版本对比',
    'what-if': 'What-If 归因',
    portfolio: '组合相关性',
    settings: 'Agent 配置'
  },
  '/alpha-rsi': {
    assets: '策略资产与选参',
    attribution: '数据归因与找规律',
    arena: '自进化实验场',
    registry: '盲测晋升与导出',
    config: '门禁与模型配置'
  },
  '/alerts': {
    history: '实时消息流',
    custom: '条件预警',
    quality: '规则胜率榜',
    rules: '提醒配置'
  },
  '/scorecard': {
    overview: '评估与红线',
    walkforward: '滚动验证'
  },
  '/tasks': {
    queue: '任务与批次',
    lab: '参数对比'
  },
  '/data': {
    tick: 'Tick 数据',
    warmup: '预热 Bar'
  },
  '/external-sources': {
    kline: 'K 线数据源',
    'macro-cal': '宏观与日历源',
    news: '新闻资讯源',
    webhooks: 'Webhook 通道',
    proxy: '出网代理'
  },
  '/ai-center': {
    models: '模型与路由',
    guardrails: '缓存与护栏',
    audit: '研判审计'
  },
  '/system': {
    env: '运行与数据库',
    history: '配置快照',
    logs: '系统日志'
  }
};

function attachTabLabel(resolved: ResolvedMenu, normalizedPath: string, normalizedTab?: string): ResolvedMenu {
  if (resolved.leaf.tab || !normalizedTab) return resolved;
  const label = TAB_LABELS[normalizedPath]?.[normalizedTab];
  if (!label || label === resolved.leaf.label) return resolved;
  return { ...resolved, tabLabel: label };
}

export function resolveActiveMenu(path: string, rawTab?: string | null): ResolvedMenu | null {
  const normalizedPath = path === '/datasources' ? '/external-sources' : path;
  const tab = rawTab ? (TAB_ALIASES[normalizedPath]?.[rawTab] ?? rawTab) : undefined;

  let pathFallback: ResolvedMenu | null = null;
  for (const domain of ADMIN_MENU_TREE) {
    if (domain.leaf && domain.leaf.path === normalizedPath) {
      return attachTabLabel({ domain, leaf: domain.leaf }, normalizedPath, tab);
    }
    for (const leaf of domain.children || []) {
      if (leaf.path !== normalizedPath) continue;
      if (tab && leaf.tab === tab) {
        return { domain, leaf };
      }
      if (!pathFallback) {
        pathFallback = { domain, leaf };
      }
    }
    for (const branch of domain.branches || []) {
      for (const leaf of branch.children) {
        if (leaf.path !== normalizedPath) continue;
        if (tab && leaf.tab === tab) {
          return { domain, branch, leaf };
        }
        if (!pathFallback) {
          pathFallback = { domain, branch, leaf };
        }
      }
    }
  }
  return pathFallback ? attachTabLabel(pathFallback, normalizedPath, tab) : null;
}

/**
 * Migrate legacy favorite menu keys (e.g. "/mt5-trading?tab=control", "/alerts?tab=history", "/datasources")
 * to canonical leaf keys in the refactored menu tree.
 */
export function normalizeLegacyMenuKey(rawKey: string): string | null {
  const trimmed = rawKey.trim();
  if (!trimmed.startsWith('/')) return null;
  const qIdx = trimmed.indexOf('?');
  const path = qIdx >= 0 ? trimmed.slice(0, qIdx) : trimmed;
  const tab = qIdx >= 0 ? new URLSearchParams(trimmed.slice(qIdx + 1)).get('tab') : null;
  const resolved = resolveActiveMenu(path, tab);
  return resolved?.leaf.key ?? null;
}
