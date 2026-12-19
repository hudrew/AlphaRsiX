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
        { path: 'dashboard', name: 'dashboard', component: () => import('@/views/DashboardView.vue'), meta: { group: '工作总览', title: '工作台总览' } },
        { path: 'mt5-trading', name: 'mt5-trading', component: () => import('@/views/Mt5TradingView.vue'), meta: { group: 'MT5 交易', title: '实盘终端' } },
        { path: 'mt5-backtest', name: 'mt5-backtest', component: () => import('@/views/Mt5BacktestView.vue'), meta: { group: 'MT5 交易', title: '策略回测' } },
        { path: 'alpha-rsi', name: 'alpha-rsi', component: () => import('@/views/AlphaRsiView.vue'), meta: { group: 'α-Rsi 自进化', title: 'α-Rsi 策略自进化工作台' } },
        { path: 'intel', name: 'intel', component: () => import('@/views/IntelBriefingView.vue'), meta: { group: '行情监控', title: '盘前与宏观' } },
        { path: 'matrix', name: 'matrix', component: () => import('@/views/MatrixView.vue'), meta: { group: '行情监控', title: '状态矩阵' } },
        { path: 'chart', name: 'chart', component: () => import('@/views/ChartView.vue'), meta: { group: '行情监控', title: 'K 线复盘' } },
        { path: 'indicators', name: 'indicators', component: () => import('@/views/IndicatorsView.vue'), meta: { group: '行情监控', title: '指标雷达' } },
        { path: 'calendar', name: 'calendar', component: () => import('@/views/CalendarView.vue'), meta: { group: '行情监控', title: '财经日历' } },
        { path: 'alerts', name: 'alerts', component: () => import('@/views/AlertsView.vue'), meta: { group: '预警中心', title: '预警中心' } },
        { path: 'scorecard', name: 'scorecard', component: () => import('@/views/ScorecardView.vue'), meta: { group: '量化研究', title: '评估与红线' } },
        { path: 'runs/:runId/replay', name: 'run-replay', component: () => import('@/views/RunReplayView.vue'), meta: { group: '量化研究', title: '历史批次回放' } },
        { path: 'tasks', name: 'tasks', component: () => import('@/views/TasksView.vue'), meta: { group: '量化研究', title: '任务与批次' } },
        { path: 'datasources', redirect: '/external-sources' },
        { path: 'data', name: 'data', component: () => import('@/views/DataFilesView.vue'), meta: { group: '量化研究', title: '数据管理' } },
        { path: 'external-sources', name: 'external-sources', component: () => import('@/views/ExternalSourcesView.vue'), meta: { group: '系统设置', title: '数据与通道' } },
        { path: 'instruments', name: 'instruments', component: () => import('@/views/InstrumentsView.vue'), meta: { group: '系统设置', title: '品种规格' } },
        { path: 'engine-config', name: 'engine-config', component: () => import('@/views/EngineConfigView.vue'), meta: { group: '系统设置', title: '引擎参数' } },
        { path: 'ai-center', name: 'ai-center', component: () => import('@/views/AiCenterView.vue'), meta: { group: '系统设置', title: 'AI 中心' } },
        { path: 'system', name: 'system', component: () => import('@/views/SystemView.vue'), meta: { group: '系统设置', title: '运维监控' } }
      ]
    }
  ]
});

export default router;
