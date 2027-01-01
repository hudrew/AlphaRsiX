<template>
  <el-card shadow="never" class="workflow-guide-card">
    <div class="guide-top">
      <div class="guide-title-row">
        <span class="guide-title">研究主线引导（按业务从左到右推进）</span>
        <el-tag size="small" :type="nextAction.tagType" effect="plain">
          {{ nextAction.hint }}
        </el-tag>
        <el-button
          v-if="nextAction.targetTab && nextAction.targetTab !== activeTab"
          size="small"
          type="primary"
          link
          @click="$emit('navigate', nextAction.targetTab)"
        >
          {{ nextAction.actionLabel }} →
        </el-button>
      </div>
      <div class="guide-actions">
        <el-button size="small" link type="info" @click="glossaryOpen = !glossaryOpen">
          {{ glossaryOpen ? '收起术语速查' : '新手指南 / 术语速查' }}
        </el-button>
        <el-button size="small" link type="info" @click="collapsed = !collapsed">
          {{ collapsed ? '展开流程条' : '收起' }}
        </el-button>
      </div>
    </div>

    <div v-if="!collapsed" class="step-strip" role="navigation" aria-label="α-Rsi 五步研究流程">
      <button
        v-for="step in steps"
        :key="step.tab"
        type="button"
        class="step-item"
        :class="{
          active: activeTab === step.tab,
          ready: step.ready
        }"
        @click="$emit('navigate', step.tab)"
      >
        <div class="step-head">
          <span class="step-num">{{ step.num }}</span>
          <span class="step-label">{{ step.label }}</span>
        </div>
        <div class="step-desc">{{ step.desc }}</div>
        <div class="step-foot">
          <el-tag size="small" :type="step.badgeType" effect="plain" class="step-badge">
            {{ step.statusText }}
          </el-tag>
        </div>
      </button>
    </div>

    <div v-if="glossaryOpen" class="glossary-grid">
      <div v-for="item in GLOSSARY_ITEMS" :key="item.term" class="glossary-item">
        <div class="glossary-term">{{ item.term }}</div>
        <div class="glossary-text">{{ item.meaning }}</div>
      </div>
    </div>
  </el-card>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { useAlphaRsiStore } from '@/stores/alphaRsiStore';

export type AlphaRsiTabKey = 'assets' | 'attribution' | 'arena' | 'registry' | 'config';

const props = defineProps<{
  activeTab: AlphaRsiTabKey;
}>();

defineEmits<{
  (e: 'navigate', tab: AlphaRsiTabKey): void;
}>();

const store = useAlphaRsiStore();
const collapsed = ref(false);
const glossaryOpen = ref(false);

const GLOSSARY_ITEMS = [
  {
    term: 'L1 / L2 / L3 进化层级',
    meaning: 'L1 只调 .set 数值参数（最稳妥起步）；L2 在入场过滤插槽加规则表达式；L3 调整出场/保本插槽逻辑。'
  },
  {
    term: '不可变策略版本 (v1/v2)',
    meaning: '每次修改 EA 源码、参数范围或基础 .set 时固化为新版本，避免污染历史回测成绩，且策略族累计试错 N 不清零。'
  },
  {
    term: 'Purge / Embargo 隔断期',
    meaning: '训练集与验证集之间强制留出的时间空白（默认 ≥3600 秒），防止跨区间持仓造成未来数据泄漏。'
  },
  {
    term: 'BH-FDR 显著性 (q 值)',
    meaning: '同时扫描几十个盈利因子时的多重检验校正；只有 q 值通过门槛的因子才大概率不是随机巧合。'
  },
  {
    term: 'HOLDOUT 一次性盲测',
    meaning: '完全隔离在归因与进化之外的最终考卷，每张考卷消耗一次即作废，防止反复调参“背答案”。'
  },
  {
    term: 'AI Agent 协作边界',
    meaning: 'AI 仅基于脱敏统计数据找规律并给出修改草案，无权解除熔断、热改实盘或自动下单。'
  }
];

const profileCount = computed(() => store.health?.totalProfiles ?? store.profiles.length);
const snapshotCount = computed(() => store.health?.totalSnapshots ?? 0);
const runningCount = computed(() => store.health?.runningCampaigns ?? 0);
const pendingApproveCount = computed(() => store.health?.pendingApprovals ?? 0);

const steps = computed<
  Array<{
    num: string;
    tab: AlphaRsiTabKey;
    label: string;
    desc: string;
    statusText: string;
    badgeType: 'success' | 'primary' | 'warning' | 'danger' | 'info';
    ready: boolean;
  }>
>(() => [
  {
    num: '1',
    tab: 'assets',
    label: '策略资产与选参',
    desc: '登记 EA、管理多版本、解析 .mq5/.set 可调参数与周期',
    statusText: profileCount.value > 0 ? `已登记 ${profileCount.value} 个 EA` : '待登记 EA',
    badgeType: profileCount.value > 0 ? 'success' : 'warning',
    ready: profileCount.value > 0
  },
  {
    num: '2',
    tab: 'attribution',
    label: '数据归因与找规律',
    desc: '导入交易快照、全因子挖掘，用 AI 自动/提示词找改进规律',
    statusText: snapshotCount.value > 0 ? `${snapshotCount.value} 笔快照` : '待导入数据',
    badgeType: snapshotCount.value > 0 ? 'success' : 'info',
    ready: snapshotCount.value > 0
  },
  {
    num: '3',
    tab: 'arena',
    label: '自进化实验场',
    desc: '选定版本 + 周期 + 研究参数子集，发起受控迭代与对比',
    statusText: runningCount.value > 0 ? `运行中 ${runningCount.value}` : `${store.campaigns.length} 战役`,
    badgeType: runningCount.value > 0 ? 'primary' : 'info',
    ready: store.campaigns.length > 0 || runningCount.value > 0
  },
  {
    num: '4',
    tab: 'registry',
    label: '盲测晋升与导出',
    desc: '绑定一次性 HOLDOUT 盲测、DEMO 观察与人工签发导出',
    statusText: pendingApproveCount.value > 0 ? `待审 ${pendingApproveCount.value}` : '门禁待命',
    badgeType: pendingApproveCount.value > 0 ? 'danger' : 'info',
    ready: pendingApproveCount.value > 0
  },
  {
    num: '5',
    tab: 'config',
    label: '门禁与模型配置',
    desc: '防过拟合安全底线、AI 模型路由、预算熔断与只读红线',
    statusText: store.health?.aiHarnessOnline ? 'AI 在线' : '确定性降级',
    badgeType: store.health?.aiHarnessOnline ? 'success' : 'warning',
    ready: Boolean(store.health?.aiHarnessOnline)
  }
]);

const nextAction = computed<{
  hint: string;
  actionLabel: string;
  targetTab: AlphaRsiTabKey | null;
  tagType: 'primary' | 'success' | 'warning' | 'info';
}>(() => {
  if (profileCount.value === 0) {
    return {
      hint: '推荐第 1 步：先登记你的 EA 策略并自动识别可调参数',
      actionLabel: '前往策略资产与选参',
      targetTab: 'assets',
      tagType: 'warning'
    };
  }
  if (snapshotCount.value === 0) {
    return {
      hint: '推荐第 2 步：导入 MT5 回测存档或 CSV 快照，让 AI 协助找规律',
      actionLabel: '前往数据归因与找规律',
      targetTab: 'attribution',
      tagType: 'primary'
    };
  }
  if (pendingApproveCount.value > 0) {
    return {
      hint: `已有 ${pendingApproveCount.value} 个候选策略待盲测/审批，可前往审核`,
      actionLabel: '前往盲测晋升与导出',
      targetTab: 'registry',
      tagType: 'success'
    };
  }
  if (runningCount.value > 0) {
    return {
      hint: `当前有 ${runningCount.value} 个进化战役运行中，可实时追踪试错账本`,
      actionLabel: '查看自进化实验场',
      targetTab: 'arena',
      tagType: 'primary'
    };
  }
  return {
    hint: '前置就绪：可直接用 AI 挖掘规律，或选定版本/周期/参数发起自进化',
    actionLabel: props.activeTab === 'arena' ? '去归因找规律' : '去发起自进化',
    targetTab: props.activeTab === 'arena' ? 'attribution' : 'arena',
    tagType: 'success'
  };
});
</script>

<style scoped>
.workflow-guide-card :deep(.el-card__body) {
  padding: 10px 14px;
}
.guide-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}
.guide-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.guide-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.guide-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}
.step-strip {
  margin-top: 10px;
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 8px;
}
.step-item {
  text-align: left;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-lighter);
  border-radius: 8px;
  padding: 8px 10px;
  cursor: pointer;
  transition: border-color 0.16s ease, background-color 0.16s ease, box-shadow 0.16s ease;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.step-item:hover {
  border-color: var(--el-color-primary-light-5);
}
.step-item.active {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
  box-shadow: 0 0 0 1px var(--el-color-primary-light-7);
}
.step-head {
  display: flex;
  align-items: center;
  gap: 6px;
}
.step-num {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: var(--el-fill-color-dark);
  color: var(--el-text-color-primary);
  font-size: 11px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.step-item.active .step-num,
.step-item.ready .step-num {
  background: var(--el-color-primary);
  color: #fff;
}
.step-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.step-desc {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  line-height: 1.45;
  flex: 1;
}
.step-foot {
  margin-top: 2px;
  display: flex;
  align-items: center;
}
.step-badge {
  max-width: 100%;
}
.glossary-grid {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--el-border-color-lighter);
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}
.glossary-item {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--el-fill-color-blank);
  border: 1px solid var(--el-border-color-extra-light);
}
.glossary-term {
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-primary);
  margin-bottom: 3px;
}
.glossary-text {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  line-height: 1.5;
}
@media (max-width: 1180px) {
  .step-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .glossary-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 680px) {
  .step-strip,
  .glossary-grid {
    grid-template-columns: 1fr;
  }
}
</style>
