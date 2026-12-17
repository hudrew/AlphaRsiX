<template>
  <aside class="scenario-guide" aria-label="回测归档要求">
    <p v-if="hasLegacy" class="legacy-note">所选存档含旧 HTML / XML 报告。请先核对券商时区，再另存为结构化 JSON；不修改原归档。</p>
    <p v-else-if="admissionError" class="legacy-note">归档未通过分析校验。请按以下要求核对原始报告后重新导入。</p>
    <details :open="hasLegacy || admissionError">
      <summary>结构化回测归档要求</summary>
      <ul>
        <li>明确填写 <code>currency: USD</code>；非美元或币种不明时不得直接改标 USD。</li>
        <li>在 <code>trades</code> 中提供逐笔 <code>openTimeUtcMs</code> / <code>closeTimeUtcMs</code>（UTC 毫秒整数），保留品种、手数和净收益。</li>
        <li>声明 UTC 起止日期 <code>periodRange</code>。开始日包含，结束日不包含；逐笔成交都必须在区间内。</li>
        <li>逐笔净收益合计（含手续费、隔夜费）和笔数须与报告汇总对账，净收益差额不得超过 0.02 USD。</li>
      </ul>
      <p>用券商确认的时区与夏令时规则换算，再到「回测存档库」导入。仅换扩展名或猜测时间不算规范化；JSON 也须通过服务器校验。</p>
    </details>
  </aside>
</template>
<script setup lang="ts">
defineProps<{hasLegacy?: boolean; admissionError?: boolean}>();
</script>
<style scoped>
.scenario-guide { margin: 8px 0 12px; padding: 8px 12px; border: 1px solid var(--el-border-color); border-radius: 6px; }
summary { cursor: pointer; }
.legacy-note { color: var(--el-color-warning-dark-2); margin: 0 0 6px; }
ul { padding-inline-start: 22px; }
</style>
