<template>
  <div class="arena-pane">
    <el-alert
      title="进化竞技场（Phase 2–3 就绪骨架）"
      description="数据库表 t_rsi_campaign / t_rsi_trial / t_rsi_evolution_memory 与四道硬裁判门引擎已就绪。完成 Phase 1 实盘/回测特征快照归因验通后，将在 Phase 2 接入本机 MT5 Headless 自动编译与 L1 参数寻优闭环。"
      type="info"
      show-icon
      :closable="false"
    />

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr">
          <span>LangGraph + 四层 AI Harness 受控进化流水线</span>
          <el-tag size="small" type="info" effect="plain">HOLDOUT 物理隔离</el-tag>
        </div>
      </template>
      <el-steps :active="0" align-center finish-status="success">
        <el-step title="Layer 1 上下文" description="归因摘要 + 历史教训" />
        <el-step title="Layer 2 护栏" description="MQL5 静态审计 + Slot 边界" />
        <el-step title="红队审查" description="Critic 拦截过拟合" />
        <el-step title="MT5 静默回测" description="便携实例真实 Tick" />
        <el-step title="Layer 3 裁判门" description="显著性 / WFA / 压力 / 高原" />
        <el-step title="Layer 4 记忆" description="不可擦除账本 + 早停" />
      </el-steps>
    </el-card>

    <el-card shadow="never">
      <template #header>
        <div class="card-hdr"><span>不可擦除试错账本 (Trials Ledger)</span></div>
      </template>
      <el-empty description="当前尚无进化战役记录（Phase 2 开启自动回测闭环后展示）" />
    </el-card>
  </div>
</template>

<script setup lang="ts">
</script>

<style scoped>
.arena-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
</style>
