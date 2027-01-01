export type MenuBadgeKey =
  | 'mt5Positions'
  | 'mt5BtRunning'
  | 'rsiRunning'
  | 'rsiPendingApprove'
  | 'imminentGold'
  | 'unreadAlerts'
  | 'runningTasks';

export interface MenuLeaf {
  key: string;
  path: string;
  tab?: string;
  label: string;
  icon: string;
  keywords?: string[];
  badgeKey?: MenuBadgeKey;
  badgeTone?: 'danger' | 'primary';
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
}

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
    branches: [
      {
        key: 'branch-market-chart',
        label: '盘面图表',
        icon: 'TrendCharts',
        children: [
          {
            key: '/chart',
            path: '/chart',
            label: 'K 线复盘',
            icon: 'TrendCharts',
            keywords: ['chart', 'k线', '全周期 K 线复盘', 'vpvr', '订单流', '资金炸弹']
          },
          {
            key: '/indicators?tab=radar',
            path: '/indicators',
            tab: 'radar',
            label: '指标雷达',
            icon: 'DataLine',
            keywords: ['indicators', '指标', '技术指标扫描雷达', 'rsi', 'ema', 'macd', 'boll']
          }
        ]
      },
      {
        key: 'branch-market-state',
        label: '行情态势',
        icon: 'Grid',
        children: [
          {
            key: '/matrix?tab=matrix',
            path: '/matrix',
            tab: 'matrix',
            label: '状态矩阵',
            icon: 'Grid',
            keywords: ['matrix', '矩阵', '全景状态矩阵', '八周期', '8周期', '状态']
          },
          {
            key: '/matrix?tab=radar',
            path: '/matrix',
            tab: 'radar',
            label: '跨品种雷达',
            icon: 'Aim',
            keywords: ['radar', '机会', '跨品种机会与相关性', '货币强弱', '相关性', 'cross']
          },
          {
            key: '/intel?tab=briefing',
            path: '/intel',
            tab: 'briefing',
            label: '盘前与宏观',
            icon: 'Compass',
            keywords: ['intel', '三盘', '前瞻', '盘前瞻与宏观情报', '宏观', 'dxy', '关键位']
          }
        ]
      },
      {
        key: 'branch-market-calendar',
        label: '日历资讯',
        icon: 'Calendar',
        children: [
          {
            key: '/calendar?tab=calendar',
            path: '/calendar',
            tab: 'calendar',
            label: '财经日历',
            icon: 'Calendar',
            keywords: ['calendar', '日历', '财经事件日历', '非农', 'nfp', 'cpi', 'fomc'],
            badgeKey: 'imminentGold',
            badgeTone: 'danger'
          },
          {
            key: '/calendar?tab=news',
            path: '/calendar',
            tab: 'news',
            label: '黄金资讯',
            icon: 'Document',
            keywords: ['news', '黄金', 'XAUUSD', '金十', '快讯', '新闻']
          },
          {
            key: '/calendar?tab=outlook',
            path: '/calendar',
            tab: 'outlook',
            label: '事件预判',
            icon: 'MagicStick',
            keywords: ['outlook', '预判', '事件前指标联动预判', '情景推演', '冲击']
          },
          {
            key: '/calendar?tab=guide',
            path: '/calendar',
            tab: 'guide',
            label: '冲击模板',
            icon: 'Document',
            keywords: ['guide', '模板', '冲击规律与事件模板', '规律']
          }
        ]
      }
    ]
  },
  {
    key: 'domain-mt5',
    label: 'MT5 交易',
    icon: 'SwitchButton',
    branches: [
      {
        key: 'branch-mt5-live',
        label: '实盘终端',
        icon: 'SwitchButton',
        children: [
          {
            key: '/mt5-trading?tab=control',
            path: '/mt5-trading',
            tab: 'control',
            label: '策略与持仓',
            icon: 'SwitchButton',
            keywords: ['mt5', '实盘', '开关', '策略开关与实时持仓', '持仓', 'magic'],
            badgeKey: 'mt5Positions',
            badgeTone: 'primary'
          },
          {
            key: '/mt5-trading?tab=deals',
            path: '/mt5-trading',
            tab: 'deals',
            label: '净值与平仓',
            icon: 'TrendCharts',
            keywords: ['mt5', '净值', '盈亏曲线', '日内净值与平仓记录', '平仓', 'deals']
          },
          {
            key: '/mt5-trading?tab=audit',
            path: '/mt5-trading',
            tab: 'audit',
            label: '风控审计',
            icon: 'Tickets',
            keywords: ['mt5', '审计', '风控', '开关与风控审计日志', 'audit']
          }
        ]
      },
      {
        key: 'branch-mt5-backtest',
        label: '策略回测',
        icon: 'Cpu',
        children: [
          {
            key: '/mt5-backtest?tab=runner',
            path: '/mt5-backtest',
            tab: 'runner',
            label: '回测控制台',
            icon: 'VideoPlay',
            keywords: ['mt5', '回测', '回测任务控制台', 'tester', 'ea', 'set'],
            badgeKey: 'mt5BtRunning',
            badgeTone: 'primary'
          },
          {
            key: '/mt5-backtest?tab=archives',
            path: '/mt5-backtest',
            tab: 'archives',
            label: '回测存档库',
            icon: 'Collection',
            keywords: ['mt5', '存档', '报告', 'ai诊断', 'archive']
          },
          {
            key: '/mt5-backtest?tab=compare',
            path: '/mt5-backtest',
            tab: 'compare',
            label: '版本对比',
            icon: 'ScaleToOriginal',
            keywords: ['mt5', '对比', '多版本 A/B 对比', 'compare', 'ab']
          },
          {
            key: '/mt5-backtest?tab=what-if',
            path: '/mt5-backtest',
            tab: 'what-if',
            label: 'What-If 归因',
            icon: 'Histogram',
            keywords: ['mt5', 'what-if', '归因', '模拟', '滑点', '日止损']
          },
          {
            key: '/mt5-backtest?tab=portfolio',
            path: '/mt5-backtest',
            tab: 'portfolio',
            label: '组合相关性',
            icon: 'Grid',
            keywords: ['mt5', 'portfolio', '组合', '相关性', '风险乘数', '权重']
          },
          {
            key: '/mt5-backtest?tab=settings',
            path: '/mt5-backtest',
            tab: 'settings',
            label: 'Agent 配置',
            icon: 'Tools',
            keywords: ['mt5', 'agent', 'Agent 与自动存档配置', '自动存档', '时区']
          }
        ]
      }
    ]
  },
  {
    key: 'domain-alpha-rsi',
    label: 'α-Rsi 自进化',
    icon: 'MagicStick',
    children: [
      {
        key: '/alpha-rsi?tab=assets',
        path: '/alpha-rsi',
        tab: 'assets',
        label: '策略资产与选参',
        icon: 'Files',
        keywords: ['α-rsi', 'alpha-rsi', '策略', 'ea', 'mq5', 'set', '版本', '参数', '多周期', '选参']
      },
      {
        key: '/alpha-rsi?tab=attribution',
        path: '/alpha-rsi',
        tab: 'attribution',
        label: '数据归因与找规律',
        icon: 'Histogram',
        keywords: ['α-rsi', 'alpha-rsi', '归因', '热力图', '因子挖掘', 'ai', 'agent', '找规律', '提示词']
      },
      {
        key: '/alpha-rsi?tab=arena',
        path: '/alpha-rsi',
        tab: 'arena',
        label: '自进化实验场',
        icon: 'Cpu',
        keywords: ['α-rsi', 'alpha-rsi', '进化', '战役', '实验场', 'harness', 'langgraph', '迭代'],
        badgeKey: 'rsiRunning',
        badgeTone: 'primary'
      },
      {
        key: '/alpha-rsi?tab=registry',
        path: '/alpha-rsi',
        tab: 'registry',
        label: '盲测晋升与导出',
        icon: 'Collection',
        keywords: ['α-rsi', 'alpha-rsi', 'holdout', '盲测', '晋升', '审批', '漂移', '导出'],
        badgeKey: 'rsiPendingApprove',
        badgeTone: 'danger'
      },
      {
        key: '/alpha-rsi?tab=config',
        path: '/alpha-rsi',
        tab: 'config',
        label: '门禁与模型配置',
        icon: 'Tools',
        keywords: ['α-rsi', 'alpha-rsi', 'harness', '门禁', '预算', '模型', '红线', '配置']
      }
    ]
  },
  {
    key: 'domain-alerts',
    label: '预警中心',
    icon: 'Bell',
    branches: [
      {
        key: 'branch-alerts-ops',
        label: '预警处置',
        icon: 'Bell',
        children: [
          {
            key: '/alerts?tab=history',
            path: '/alerts',
            tab: 'history',
            label: '实时消息流',
            icon: 'Bell',
            keywords: ['alerts', '提醒', '实时提醒消息流', '消息', '告警'],
            badgeKey: 'unreadAlerts',
            badgeTone: 'danger'
          },
          {
            key: '/alerts?tab=custom',
            path: '/alerts',
            tab: 'custom',
            label: '条件预警',
            icon: 'AlarmClock',
            keywords: ['custom', '自定义价位/条件预警', '价位预警', '条件']
          },
          {
            key: '/alerts?tab=quality',
            path: '/alerts',
            tab: 'quality',
            label: '规则胜率榜',
            icon: 'Trophy',
            keywords: ['quality', '规则历史胜率榜', '胜率', '排行']
          }
        ]
      },
      {
        key: 'branch-alerts-cfg',
        label: '预警配置',
        icon: 'Operation',
        children: [
          {
            key: '/alerts?tab=symbols',
            path: '/alerts',
            tab: 'symbols',
            label: '监控品种',
            icon: 'Coin',
            keywords: ['alerts', '品种', '监控品种范围', '监控范围']
          },
          {
            key: '/alerts?tab=rules',
            path: '/alerts',
            tab: 'rules',
            label: '规则与免打扰',
            icon: 'Setting',
            keywords: ['alerts', '规则', '触发规则与免打扰', '免打扰', '冷却']
          }
        ]
      }
    ]
  },
  {
    key: 'domain-lab',
    label: '量化研究',
    icon: 'DataAnalysis',
    branches: [
      {
        key: 'branch-lab-eval',
        label: '引擎评估',
        icon: 'DataAnalysis',
        children: [
          {
            key: '/scorecard?tab=overview',
            path: '/scorecard',
            tab: 'overview',
            label: '评估与红线',
            icon: 'DataAnalysis',
            keywords: ['scorecard', '红线', '三维评估与红线中心', '混淆矩阵', '分离度', 'oos']
          },
          {
            key: '/scorecard?tab=walkforward',
            path: '/scorecard',
            tab: 'walkforward',
            label: '滚动验证',
            icon: 'Histogram',
            keywords: ['walk-forward', '滚动 Walk-Forward 验证', '时间一致性', '滚动验证']
          },
          {
            key: '/tasks?tab=queue',
            path: '/tasks',
            tab: 'queue',
            label: '任务与批次',
            icon: 'VideoPlay',
            keywords: ['tasks', 'runs', '引擎任务与历史批次', '批次', '回放', '任务'],
            badgeKey: 'runningTasks',
            badgeTone: 'primary'
          },
          {
            key: '/tasks?tab=lab',
            path: '/tasks',
            tab: 'lab',
            label: '参数对比',
            icon: 'Compass',
            keywords: ['grid', '参数扫描', '参数高原与双批次对比', 'ab对比', 'diff', '高原']
          }
        ]
      },
      {
        key: 'branch-lab-data',
        label: '数据管理',
        icon: 'FolderOpened',
        children: [
          {
            key: '/data?tab=tick',
            path: '/data',
            tab: 'tick',
            label: 'Tick 数据',
            icon: 'FolderOpened',
            keywords: ['data', 'tick', 'csv', 'Tick CSV 与质量体检', '体检', '上传']
          },
          {
            key: '/data?tab=warmup',
            path: '/data',
            tab: 'warmup',
            label: '预热 Bar',
            icon: 'Files',
            keywords: ['warmup', '预热', '历史预热 Bar 种子', 'bar', '种子']
          }
        ]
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
        label: '引擎配置',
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
            keywords: ['quartz', 'cron', '定时', '定时调度配置 (Quartz)', '调度', '三盘']
          }
        ]
      },
      {
        key: 'branch-cfg-external',
        label: '数据与通道',
        icon: 'Connection',
        children: [
          {
            key: '/external-sources?tab=kline',
            path: '/external-sources',
            tab: 'kline',
            label: 'K 线数据源',
            icon: 'Connection',
            keywords: ['kline', '数据源', 'K 线行情数据源', 'yahoo', 'twelvedata', '切换']
          },
          {
            key: '/external-sources?tab=macro-cal',
            path: '/external-sources',
            tab: 'macro-cal',
            label: '宏观与日历源',
            icon: 'Link',
            keywords: ['macro', 'calendar', '宏观与日历数据源', '宏观源', '日历源']
          },
          {
            key: '/external-sources?tab=news',
            path: '/external-sources',
            tab: 'news',
            label: '新闻资讯源',
            icon: 'Document',
            keywords: ['news', '资讯', '新闻源', 'RSS', 'X', 'telegram']
          },
          {
            key: '/external-sources?tab=webhooks',
            path: '/external-sources',
            tab: 'webhooks',
            label: 'Webhook 通道',
            icon: 'Promotion',
            keywords: ['webhook', 'Webhook 推送通道', '钉钉', '飞书', 'telegram', '推送']
          },
          {
            key: '/external-sources?tab=proxy',
            path: '/external-sources',
            tab: 'proxy',
            label: '出网代理',
            icon: 'Switch',
            keywords: ['proxy', '代理', '全局出网代理', '网络']
          }
        ]
      },
      {
        key: 'branch-cfg-ai',
        label: 'AI 中心',
        icon: 'MagicStick',
        children: [
          {
            key: '/ai-center?tab=models',
            path: '/ai-center',
            tab: 'models',
            label: '模型与路由',
            icon: 'MagicStick',
            keywords: ['ai', 'llm', '模型', '模型档案与场景路由', 'deepseek', 'qwen', '路由']
          },
          {
            key: '/ai-center?tab=guardrails',
            path: '/ai-center',
            tab: 'guardrails',
            label: '缓存与护栏',
            icon: 'Lock',
            keywords: ['ai', '缓存', '缓存与安全护栏', 'yaml', '护栏', '密钥']
          },
          {
            key: '/ai-center?tab=audit',
            path: '/ai-center',
            tab: 'audit',
            label: '研判审计',
            icon: 'DocumentChecked',
            keywords: ['ai', '审计', '研判审计与灰区归因', 'rag', '否决', '归因']
          }
        ]
      },
      {
        key: 'branch-cfg-ops',
        label: '运维监控',
        icon: 'Monitor',
        children: [
          {
            key: '/system?tab=env',
            path: '/system',
            tab: 'env',
            label: '运行与数据库',
            icon: 'Monitor',
            keywords: ['system', 'jvm', 'postgres', '运行环境与数据库探活', '数据库', 'schema']
          },
          {
            key: '/system?tab=history',
            path: '/system',
            tab: 'history',
            label: '配置快照',
            icon: 'RefreshLeft',
            keywords: ['history', '快照', '配置快照与一键回滚', '回滚', 'diff', 'yaml']
          },
          {
            key: '/system?tab=logs',
            path: '/system',
            tab: 'logs',
            label: '系统日志',
            icon: 'Tickets',
            keywords: ['logs', '日志', '实时系统日志流', 'logback', 'error']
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
 * Resolve current route path + query.tab to a 3-level menu node.
 * Legacy/alias tabs (e.g. external-sources?tab=macro -> macro-cal, mt5-backtest?tab=report -> archives)
 * are mapped cleanly so sidebar highlight, breadcrumb, and TagsView stay consistent.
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
  }
};

export function resolveActiveMenu(path: string, rawTab?: string | null): ResolvedMenu | null {
  const normalizedPath = path === '/datasources' ? '/external-sources' : path;
  const tab = rawTab ? (TAB_ALIASES[normalizedPath]?.[rawTab] ?? rawTab) : undefined;

  let pathFallback: ResolvedMenu | null = null;
  for (const domain of ADMIN_MENU_TREE) {
    if (domain.leaf && domain.leaf.path === normalizedPath) {
      return { domain, leaf: domain.leaf };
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
  return pathFallback;
}
