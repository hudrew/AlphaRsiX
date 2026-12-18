export type MenuBadgeKey =
  | 'mt5Positions'
  | 'mt5BtRunning'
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
    label: '指挥总览',
    icon: 'Odometer',
    leaf: {
      key: '/dashboard',
      path: '/dashboard',
      label: '工作台总览',
      icon: 'Odometer',
      keywords: ['首页', '总览', 'dashboard', 'home', 'kpi'],
      pinned: true
    }
  },
  {
    key: 'domain-market',
    label: '实时监控与行情',
    icon: 'Monitor',
    branches: [
      {
        key: 'branch-market-state',
        label: '行情态势',
        icon: 'Grid',
        children: [
          {
            key: '/matrix?tab=matrix',
            path: '/matrix',
            tab: 'matrix',
            label: '全景状态矩阵',
            icon: 'Grid',
            keywords: ['matrix', '矩阵', '八周期', '8周期', '状态']
          },
          {
            key: '/matrix?tab=radar',
            path: '/matrix',
            tab: 'radar',
            label: '跨品种机会与相关性',
            icon: 'Aim',
            keywords: ['radar', '机会', '货币强弱', '相关性', 'cross']
          },
          {
            key: '/intel?tab=briefing',
            path: '/intel',
            tab: 'briefing',
            label: '盘前瞻与宏观情报',
            icon: 'Compass',
            keywords: ['intel', '三盘', '前瞻', '宏观', 'dxy', '关键位']
          }
        ]
      },
      {
        key: 'branch-market-chart',
        label: '图表与指标',
        icon: 'TrendCharts',
        children: [
          {
            key: '/chart',
            path: '/chart',
            label: '全周期 K 线复盘',
            icon: 'TrendCharts',
            keywords: ['chart', 'k线', 'vpvr', '订单流', '资金炸弹']
          },
          {
            key: '/indicators?tab=radar',
            path: '/indicators',
            tab: 'radar',
            label: '技术指标扫描雷达',
            icon: 'DataLine',
            keywords: ['indicators', '指标', 'rsi', 'ema', 'macd', 'boll']
          }
        ]
      },
      {
        key: 'branch-market-calendar',
        label: '财经日历',
        icon: 'Calendar',
        children: [
          {
            key: '/calendar?tab=calendar',
            path: '/calendar',
            tab: 'calendar',
            label: '财经事件日历',
            icon: 'Calendar',
            keywords: ['calendar', '日历', '非农', 'nfp', 'cpi', 'fomc'],
            badgeKey: 'imminentGold',
            badgeTone: 'danger'
          },
          {
            key: '/calendar?tab=outlook',
            path: '/calendar',
            tab: 'outlook',
            label: '事件前指标联动预判',
            icon: 'MagicStick',
            keywords: ['outlook', '预判', '情景推演', '冲击']
          },
          {
            key: '/calendar?tab=guide',
            path: '/calendar',
            tab: 'guide',
            label: '冲击规律与事件模板',
            icon: 'Document',
            keywords: ['guide', '模板', '规律']
          },
          {
            key: '/calendar?tab=news',
            path: '/calendar',
            tab: 'news',
            label: '黄金资讯',
            icon: 'Document',
            keywords: ['news', '黄金', 'XAUUSD', '金十', '快讯', '新闻']
          }
        ]
      }
    ]
  },
  {
    key: 'domain-mt5',
    label: 'MT5 实盘与回测',
    icon: 'SwitchButton',
    branches: [
      {
        key: 'branch-mt5-live',
        label: '实盘开关与盈亏',
        icon: 'SwitchButton',
        children: [
          {
            key: '/mt5-trading?tab=control',
            path: '/mt5-trading',
            tab: 'control',
            label: '策略开关与实时持仓',
            icon: 'SwitchButton',
            keywords: ['mt5', '实盘', '开关', '持仓', 'magic'],
            badgeKey: 'mt5Positions',
            badgeTone: 'primary'
          },
          {
            key: '/mt5-trading?tab=deals',
            path: '/mt5-trading',
            tab: 'deals',
            label: '日内净值与平仓记录',
            icon: 'TrendCharts',
            keywords: ['mt5', '净值', '盈亏曲线', '平仓', 'deals']
          },
          {
            key: '/mt5-trading?tab=audit',
            path: '/mt5-trading',
            tab: 'audit',
            label: '开关与风控审计日志',
            icon: 'Tickets',
            keywords: ['mt5', '审计', '风控', 'audit']
          }
        ]
      },
      {
        key: 'branch-mt5-backtest',
        label: 'MT5 策略回测',
        icon: 'Cpu',
        children: [
          {
            key: '/mt5-backtest?tab=runner',
            path: '/mt5-backtest',
            tab: 'runner',
            label: '回测任务控制台',
            icon: 'VideoPlay',
            keywords: ['mt5', '回测', 'tester', 'ea', 'set'],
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
            label: '多版本 A/B 对比',
            icon: 'ScaleToOriginal',
            keywords: ['mt5', '对比', 'compare', 'ab']
          },
          {
            key: '/mt5-backtest?tab=settings',
            path: '/mt5-backtest',
            tab: 'settings',
            label: 'Agent 与自动存档配置',
            icon: 'Tools',
            keywords: ['mt5', 'agent', '自动存档', '时区']
          }
        ]
      }
    ]
  },
  {
    key: 'domain-alerts',
    label: '提醒与预警中心',
    icon: 'Bell',
    branches: [
      {
        key: 'branch-alerts-ops',
        label: '告警处置与分析',
        icon: 'Bell',
        children: [
          {
            key: '/alerts?tab=history',
            path: '/alerts',
            tab: 'history',
            label: '实时提醒消息流',
            icon: 'Bell',
            keywords: ['alerts', '提醒', '消息', '告警'],
            badgeKey: 'unreadAlerts',
            badgeTone: 'danger'
          },
          {
            key: '/alerts?tab=custom',
            path: '/alerts',
            tab: 'custom',
            label: '自定义价位/条件预警',
            icon: 'AlarmClock',
            keywords: ['custom', '价位预警', '条件']
          },
          {
            key: '/alerts?tab=quality',
            path: '/alerts',
            tab: 'quality',
            label: '规则历史胜率榜',
            icon: 'Trophy',
            keywords: ['quality', '胜率', '排行']
          }
        ]
      },
      {
        key: 'branch-alerts-cfg',
        label: '提醒策略配置',
        icon: 'Operation',
        children: [
          {
            key: '/alerts?tab=symbols',
            path: '/alerts',
            tab: 'symbols',
            label: '监控品种范围',
            icon: 'Coin',
            keywords: ['alerts', '品种', '监控范围']
          },
          {
            key: '/alerts?tab=rules',
            path: '/alerts',
            tab: 'rules',
            label: '触发规则与免打扰',
            icon: 'Setting',
            keywords: ['alerts', '规则', '免打扰', '冷却']
          }
        ]
      }
    ]
  },
  {
    key: 'domain-lab',
    label: '量化评估与数据',
    icon: 'DataAnalysis',
    branches: [
      {
        key: 'branch-lab-eval',
        label: '引擎评估与调优',
        icon: 'DataAnalysis',
        children: [
          {
            key: '/scorecard?tab=overview',
            path: '/scorecard',
            tab: 'overview',
            label: '三维评估与红线中心',
            icon: 'DataAnalysis',
            keywords: ['scorecard', '红线', '混淆矩阵', '分离度', 'oos']
          },
          {
            key: '/scorecard?tab=walkforward',
            path: '/scorecard',
            tab: 'walkforward',
            label: '滚动 Walk-Forward 验证',
            icon: 'Histogram',
            keywords: ['walk-forward', '时间一致性', '滚动验证']
          },
          {
            key: '/tasks?tab=queue',
            path: '/tasks',
            tab: 'queue',
            label: '引擎任务与历史批次',
            icon: 'VideoPlay',
            keywords: ['tasks', 'runs', '批次', '回放', '任务'],
            badgeKey: 'runningTasks',
            badgeTone: 'primary'
          },
          {
            key: '/tasks?tab=lab',
            path: '/tasks',
            tab: 'lab',
            label: '参数高原与双批次对比',
            icon: 'Compass',
            keywords: ['grid', '参数扫描', 'ab对比', 'diff', '高原']
          }
        ]
      },
      {
        key: 'branch-lab-research',
        label: 'Alpha 隔离研究',
        icon: 'Collection',
        children: [
          {
            key: '/research?tab=tasks',
            path: '/research',
            tab: 'tasks',
            label: '研究任务与审批发布',
            icon: 'Checked',
            keywords: ['research', 'alpha', '盲测', '审批']
          },
          {
            key: '/research?tab=factors',
            path: '/research',
            tab: 'factors',
            label: '内置因子训练计算',
            icon: 'DataAnalysis',
            keywords: ['factor', '因子', 'MTF', 'REV', '训练']
          },
          {
            key: '/research?tab=dialogue',
            path: '/research',
            tab: 'dialogue',
            label: '对话研究',
            icon: 'DataAnalysis',
            keywords: ['dialogue', '因子', '秒级', '合成演示']
          },
          {
            key: '/research?tab=plan',
            path: '/research',
            tab: 'plan',
            label: '研究计划与离线报告',
            icon: 'Reading',
            keywords: ['research', '计划', '离线报告', '试点']
          }
        ]
      },
      {
        key: 'branch-lab-data',
        label: '行情数据管理',
        icon: 'FolderOpened',
        children: [
          {
            key: '/data?tab=tick',
            path: '/data',
            tab: 'tick',
            label: 'Tick CSV 与质量体检',
            icon: 'FolderOpened',
            keywords: ['data', 'tick', 'csv', '体检', '上传']
          },
          {
            key: '/data?tab=warmup',
            path: '/data',
            tab: 'warmup',
            label: '历史预热 Bar 种子',
            icon: 'Files',
            keywords: ['warmup', '预热', 'bar', '种子']
          }
        ]
      }
    ]
  },
  {
    key: 'domain-settings',
    label: '系统配置与运维',
    icon: 'Setting',
    branches: [
      {
        key: 'branch-cfg-core',
        label: '核心策略与调度',
        icon: 'Setting',
        children: [
          {
            key: '/instruments',
            path: '/instruments',
            label: '品种规格管理',
            icon: 'Coin',
            keywords: ['instruments', '品种', 'pipsize', '滑点', '手续费']
          },
          {
            key: '/engine-config',
            path: '/engine-config',
            label: '引擎三层参数配置',
            icon: 'Setting',
            keywords: ['engine', 'yaml', '三层参数', 'profile', '阈值']
          },
          {
            key: '/indicators?tab=config',
            path: '/indicators',
            tab: 'config',
            label: '技术指标计算参数',
            icon: 'SetUp',
            keywords: ['indicators', 'yaml', '指标参数', 'vpvr', '订单流']
          },
          {
            key: '/intel?tab=schedule',
            path: '/intel',
            tab: 'schedule',
            label: '定时调度配置 (Quartz)',
            icon: 'Timer',
            keywords: ['quartz', 'cron', '定时', '调度', '三盘']
          }
        ]
      },
      {
        key: 'branch-cfg-external',
        label: '外部数据源与通道',
        icon: 'Connection',
        children: [
          {
            key: '/external-sources?tab=kline',
            path: '/external-sources',
            tab: 'kline',
            label: 'K 线行情数据源',
            icon: 'Connection',
            keywords: ['kline', '数据源', 'yahoo', 'twelvedata', '切换']
          },
          {
            key: '/external-sources?tab=macro-cal',
            path: '/external-sources',
            tab: 'macro-cal',
            label: '宏观与日历数据源',
            icon: 'Link',
            keywords: ['macro', 'calendar', '宏观源', '日历源']
          },
          {
            key: '/external-sources?tab=webhooks',
            path: '/external-sources',
            tab: 'webhooks',
            label: 'Webhook 推送通道',
            icon: 'Promotion',
            keywords: ['webhook', '钉钉', '飞书', 'telegram', '推送']
          },
          {
            key: '/external-sources?tab=proxy',
            path: '/external-sources',
            tab: 'proxy',
            label: '全局出网代理',
            icon: 'Switch',
            keywords: ['proxy', '代理', '网络']
          },
          {
            key: '/external-sources?tab=news',
            path: '/external-sources',
            tab: 'news',
            label: '新闻源',
            icon: 'Document',
            keywords: ['news', '资讯', '新闻源', 'RSS', 'X', 'telegram']
          }
        ]
      },
      {
        key: 'branch-cfg-ai',
        label: 'AI 认知中心',
        icon: 'MagicStick',
        children: [
          {
            key: '/ai-center?tab=models',
            path: '/ai-center',
            tab: 'models',
            label: '模型档案与场景路由',
            icon: 'MagicStick',
            keywords: ['ai', 'llm', '模型', 'deepseek', 'qwen', '路由']
          },
          {
            key: '/ai-center?tab=guardrails',
            path: '/ai-center',
            tab: 'guardrails',
            label: '缓存与安全护栏',
            icon: 'Lock',
            keywords: ['ai', '缓存', 'yaml', '护栏', '密钥']
          },
          {
            key: '/ai-center?tab=audit',
            path: '/ai-center',
            tab: 'audit',
            label: '研判审计与灰区归因',
            icon: 'DocumentChecked',
            keywords: ['ai', '审计', 'rag', '否决', '归因']
          }
        ]
      },
      {
        key: 'branch-cfg-ops',
        label: '系统运维监控',
        icon: 'Monitor',
        children: [
          {
            key: '/system?tab=env',
            path: '/system',
            tab: 'env',
            label: '运行环境与数据库探活',
            icon: 'Monitor',
            keywords: ['system', 'jvm', 'postgres', '数据库', 'schema']
          },
          {
            key: '/system?tab=history',
            path: '/system',
            tab: 'history',
            label: '配置快照与一键回滚',
            icon: 'RefreshLeft',
            keywords: ['history', '快照', '回滚', 'diff', 'yaml']
          },
          {
            key: '/system?tab=logs',
            path: '/system',
            tab: 'logs',
            label: '实时系统日志流',
            icon: 'Tickets',
            keywords: ['logs', '日志', 'logback', 'error']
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
