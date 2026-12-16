import { createRouter, createWebHistory } from 'vue-router';
import AdminLayout from '@/layout/AdminLayout.vue';

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      component: AdminLayout,
      redirect: '/dashboard',
      children: [
        { path: 'dashboard', name: 'dashboard', component: () => import('@/views/DashboardView.vue'), meta: { group: '工作台与监控', title: '工作台总览' } },
        { path: 'mt5-trading', name: 'mt5-trading', component: () => import('@/views/Mt5TradingView.vue'), meta: { group: '工作台与监控', title: 'MT5 策略与实盘盈亏' } },
        { path: 'mt5-backtest', name: 'mt5-backtest', component: () => import('@/views/Mt5BacktestView.vue'), meta: { group: '工作台与监控', title: 'MT5 策略回测与存档' } },
        { path: 'intel', name: 'intel', component: () => import('@/views/IntelBriefingView.vue'), meta: { group: '工作台与监控', title: '盘前瞻与宏观情报' } },
        { path: 'matrix', name: 'matrix', component: () => import('@/views/MatrixView.vue'), meta: { group: '工作台与监控', title: '全景状态矩阵' } },
        { path: 'chart', name: 'chart', component: () => import('@/views/ChartView.vue'), meta: { group: '工作台与监控', title: '全周期 K 线复盘' } },
        { path: 'indicators', name: 'indicators', component: () => import('@/views/IndicatorsView.vue'), meta: { group: '工作台与监控', title: '技术指标雷达' } },
        { path: 'calendar', name: 'calendar', component: () => import('@/views/CalendarView.vue'), meta: { group: '工作台与监控', title: '财经日历与大事件' } },
        { path: 'alerts', name: 'alerts', component: () => import('@/views/AlertsView.vue'), meta: { group: '工作台与监控', title: '消息提醒管理' } },
        { path: 'scorecard', name: 'scorecard', component: () => import('@/views/ScorecardView.vue'), meta: { group: '工作台与监控', title: '评估与红线中心' } },
        { path: 'research', name: 'research', component: () => import('@/views/ResearchView.vue'), meta: { group: '任务与数据', title: 'Alpha 研究中心' } },
        { path: 'runs/:runId/replay', name: 'run-replay', component: () => import('@/views/RunReplayView.vue'), meta: { title: '历史批次回放' } },
        { path: 'tasks', name: 'tasks', component: () => import('@/views/TasksView.vue'), meta: { group: '任务与数据', title: '回测任务与批次' } },
        { path: 'datasources', redirect: '/external-sources' },
        { path: 'data', name: 'data', component: () => import('@/views/DataFilesView.vue'), meta: { group: '任务与数据', title: '数据文件管理' } },
        { path: 'external-sources', name: 'external-sources', component: () => import('@/views/ExternalSourcesView.vue'), meta: { group: '引擎与策略配置', title: '外部接口与数据源中心' } },
        { path: 'instruments', name: 'instruments', component: () => import('@/views/InstrumentsView.vue'), meta: { group: '引擎与策略配置', title: '品种规格管理' } },
        { path: 'engine-config', name: 'engine-config', component: () => import('@/views/EngineConfigView.vue'), meta: { group: '引擎与策略配置', title: '三层参数配置' } },
        { path: 'ai-center', name: 'ai-center', component: () => import('@/views/AiCenterView.vue'), meta: { group: '引擎与策略配置', title: 'AI 认知与审计' } },
        { path: 'system', name: 'system', component: () => import('@/views/SystemView.vue'), meta: { group: '系统运维', title: '系统运行监控' } }
      ]
    }
  ]
});

export default router;
