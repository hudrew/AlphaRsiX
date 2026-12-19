<template>
  <div class="registry-pane">
    <el-alert
      title="安全红线：AI 仅产候选，严禁自动直推或热改实盘"
      description="任何通过四道裁判门的候选策略必须经由人工审核：BACKTEST_PASS → 一次性 HOLDOUT 盲测预登记 → DEMO 模拟盘观察 → 人工签发导出 .set / .mq5 制品包。"
      type="warning"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>候选策略晋升流水线 (t_rsi_candidate_promotion)</span>
          <el-tag size="small" type="danger" effect="plain">仅 ADMIN 可签发</el-tag>
        </div>
      </template>
      <el-empty description="暂无待审批候选策略" />
    </el-card>
  </div>
</template>

<script setup lang="ts">
</script>

<style scoped>
.registry-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
</style>
